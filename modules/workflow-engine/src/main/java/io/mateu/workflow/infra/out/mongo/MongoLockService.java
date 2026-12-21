package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.time.EngineClock;
import jakarta.annotation.PostConstruct;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The definition-declared locks ({@code LOCK}/{@code acquire}) in MongoDB: holders in {@code ec_lock_holder},
 * the FIFO queues in {@code ec_lock_waiter}. Every operation runs under one {@link MongoMutex} name per
 * lock — the JDBC store's row lock — so a release hands the lock to exactly one waiter on any node.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoLockService implements LockService {

    static final String HOLDERS = "ec_lock_holder";
    static final String WAITERS = "ec_lock_waiter";
    private static final char SEP = '\u0000';

    final MongoTemplate mongo;
    MongoMutex mutex;
    private final AtomicLong sequence = new AtomicLong();

    @Value("${workflow.lock.lease-ms:900000}")
    long leaseMs = 900_000;

    public MongoLockService(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @PostConstruct
    void init() {
        mutex = new MongoMutex(mongo, "ec_lock_mutex", 60_000);
    }

    private static String id(String lockName, String lockKey) {
        return lockName + SEP + lockKey;
    }

    private LocalDateTime newLease() {
        return EngineClock.now().plusNanos(leaseMs * 1_000_000);
    }

    private Document holder(String id) {
        return mongo.findById(id, Document.class, HOLDERS);
    }

    private void hold(String id, String lockName, String lockKey, String processId, String stepExecutionId) {
        mongo.save(new Document("_id", id).append("lockName", lockName).append("lockKey", lockKey)
                .append("processId", processId).append("stepExecutionId", stepExecutionId)
                .append("leaseDeadline", MongoDocuments.bson(newLease())), HOLDERS);
    }

    @Override
    public Outcome acquire(String lockName, String lockKey, String processId, String stepExecutionId) {
        var id = id(lockName, lockKey);
        return mutex.with(id, () -> {
            var current = holder(id);
            if (current == null) {
                hold(id, lockName, lockKey, processId, stepExecutionId);
                return Outcome.ACQUIRED;
            }
            if (processId.equals(current.getString("processId"))) {
                return Outcome.ACQUIRED; // reentrant
            }
            if (!mongo.exists(Query.query(Criteria.where("lockId").is(id).and("processId").is(processId)), WAITERS)) {
                mongo.insert(new Document("_id", java.util.UUID.randomUUID().toString()).append("lockId", id)
                        .append("lockName", lockName).append("lockKey", lockKey)
                        .append("processId", processId).append("stepExecutionId", stepExecutionId)
                        .append("enqueuedAt", new java.util.Date())
                        .append("seq", sequence.incrementAndGet()), WAITERS);
            }
            return Outcome.ENQUEUED;
        });
    }

    @Override
    public Outcome tryAcquire(String lockName, String lockKey, String processId) {
        var id = id(lockName, lockKey);
        return mutex.with(id, () -> {
            var current = holder(id);
            if (current == null) {
                hold(id, lockName, lockKey, processId, null);
                return Outcome.ACQUIRED;
            }
            return processId.equals(current.getString("processId")) ? Outcome.ACQUIRED : Outcome.BUSY;
        });
    }

    @Override
    public Optional<Grant> release(String lockName, String lockKey, String processId) {
        var id = id(lockName, lockKey);
        return mutex.with(id, () -> {
            var current = holder(id);
            if (current == null || !processId.equals(current.getString("processId"))) {
                return Optional.<Grant>empty();
            }
            return reassignOrFree(id, lockName, lockKey);
        });
    }

    /** Whether any of these processes holds a lock or waits for one — the retention purge keeps those. */
    public boolean holdsOrAwaitsAny(Collection<String> processIds) {
        return mongo.exists(Query.query(Criteria.where("processId").in(processIds)), HOLDERS)
                || mongo.exists(Query.query(Criteria.where("processId").in(processIds)), WAITERS);
    }

    @Override
    public List<Grant> releaseAll(String processId) {
        var grants = new ArrayList<Grant>();
        for (var held : mongo.find(Query.query(Criteria.where("processId").is(processId)), Document.class, HOLDERS)) {
            var id = held.getString("_id");
            mutex.with(id, () -> {
                var current = holder(id);
                if (current != null && processId.equals(current.getString("processId"))) {
                    reassignOrFree(id, current.getString("lockName"), current.getString("lockKey")).ifPresent(grants::add);
                }
                return null;
            });
        }
        mongo.remove(Query.query(Criteria.where("processId").is(processId)), WAITERS);
        return grants;
    }

    @Override
    public void expireLeases(LocalDateTime now, java.util.function.Consumer<Grant> wake) {
        var grants = new ArrayList<Grant>();
        for (var held : mongo.find(Query.query(Criteria.where("leaseDeadline").lt(MongoDocuments.bson(now))), Document.class, HOLDERS)) {
            var id = held.getString("_id");
            mutex.with(id, () -> {
                var current = holder(id);
                var deadline = current == null ? null : MongoDocuments.localDateTime(current.getDate("leaseDeadline"));
                if (deadline != null && deadline.isBefore(now)) {
                    reassignOrFree(id, current.getString("lockName"), current.getString("lockKey")).ifPresent(grants::add);
                }
                return null;
            });
        }
        grants.forEach(wake);
    }

    /** Hands the lock to the earliest waiter (a {@link Grant}) or frees it if none wait; under the lock's mutex. */
    private Optional<Grant> reassignOrFree(String id, String lockName, String lockKey) {
        var next = mongo.findAndRemove(Query.query(Criteria.where("lockId").is(id)).with(Sort.by("enqueuedAt", "seq")),
                Document.class, WAITERS);
        if (next != null) {
            hold(id, lockName, lockKey, next.getString("processId"), next.getString("stepExecutionId"));
            return Optional.of(new Grant(lockName, lockKey, next.getString("processId"), next.getString("stepExecutionId")));
        }
        mongo.remove(MongoDocuments.byId(id), HOLDERS);
        return Optional.empty();
    }
}
