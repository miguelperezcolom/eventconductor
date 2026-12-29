package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.application.services.EventFailures;
import io.mateu.workflow.time.EngineClock;
import jakarta.annotation.PostConstruct;
import org.bson.Document;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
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
@Slf4j
public class MongoLockService implements LockService {

    static final String HOLDERS = "ec_lock_holder";
    static final String WAITERS = "ec_lock_waiter";
    /** On a holder that was handed the lock and, for all this store knows, does not know it yet. */
    static final String UNWOKEN = "unwoken";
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
        return EngineClock.after(java.time.Duration.ofMillis(leaseMs));
    }

    private Document holder(String id) {
        return mongo.findById(id, Document.class, HOLDERS);
    }

    private void hold(String id, String lockName, String lockKey, String processId, String stepExecutionId) {
        mongo.save(holderDocument(id, lockName, lockKey, processId, stepExecutionId), HOLDERS);
    }

    private Document holderDocument(String id, String lockName, String lockKey, String processId, String stepExecutionId) {
        return new Document("_id", id).append("lockName", lockName).append("lockKey", lockKey)
                .append("processId", processId).append("stepExecutionId", stepExecutionId)
                .append("leaseDeadline", MongoDocuments.bson(newLease()));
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
    public List<Outcome> acquireAll(List<Request> requests, String processId) {
        var ids = requests.stream().sorted(TOGETHER).map(request -> id(request.lockName(), request.lockKey()))
                .distinct().toList();
        return holdingEach(ids, () -> acquireEach(requests, processId));
    }

    /** Runs {@code action} holding the mutex of every one of these locks, taken in the order given. */
    private <T> T holdingEach(List<String> ids, java.util.function.Supplier<T> action) {
        return ids.isEmpty() ? action.get()
                : mutex.with(ids.get(0), () -> holdingEach(ids.subList(1, ids.size()), action));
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
            return reassignOrFree(current);
        });
    }

    /** Whether any of these processes holds a lock or waits for one — the retention purge keeps those. */
    public boolean holdsOrAwaitsAny(Collection<String> processIds) {
        return mongo.exists(Query.query(Criteria.where("processId").in(processIds)), HOLDERS)
                || mongo.exists(Query.query(Criteria.where("processId").in(processIds)), WAITERS);
    }

    @Override
    public void pin(String processId) {
        mongo.updateMulti(Query.query(Criteria.where("processId").is(processId).and("leaseDeadline").ne(null)),
                new org.springframework.data.mongodb.core.query.Update().unset("leaseDeadline"), HOLDERS);
    }

    @Override
    public void unpin(String processId) {
        mongo.updateMulti(Query.query(Criteria.where("processId").is(processId).and("leaseDeadline").is(null)),
                new org.springframework.data.mongodb.core.query.Update().set("leaseDeadline",
                        MongoDocuments.bson(newLease())), HOLDERS);
    }

    @Override
    public List<Grant> releaseAll(String processId) {
        var grants = new ArrayList<Grant>();
        for (var held : mongo.find(Query.query(Criteria.where("processId").is(processId)), Document.class, HOLDERS)) {
            var id = held.getString("_id");
            mutex.with(id, () -> {
                var current = holder(id);
                if (current != null && processId.equals(current.getString("processId"))) {
                    reassignOrFree(current).ifPresent(grants::add);
                }
                return null;
            });
        }
        leaveQueues(processId);
        return grants;
    }

    @Override
    public List<Held> heldBy(String processId) {
        return mongo.find(Query.query(Criteria.where("processId").is(processId)), Document.class, HOLDERS).stream()
                .map(held -> new Held(held.getString("lockName"), held.getString("lockKey"))).toList();
    }

    @Override
    public void leaveQueues(String processId) {
        mongo.remove(Query.query(Criteria.where("processId").is(processId)), WAITERS);
    }

    /**
     * Renews or passes on every expired lock, then wakes every holder that was handed one and not woken yet: by this pass,
     * or by a release or an earlier pass whose wake a fault prevented. There is no transaction to put the hand-over
     * and the wake in, so the hand-over leaves {@link #UNWOKEN} on the lock, in the same write, until the wake is
     * done. An unwoken holder's lease does not expire: it never got to run.
     */
    @Override
    public void expireLeases(LocalDateTime now, java.util.function.Predicate<String> stillNeedsIt,
                             java.util.function.Consumer<Grant> wake) {
        var expired = Criteria.where("leaseDeadline").lt(MongoDocuments.bson(now)).and(UNWOKEN).ne(true);
        for (var held : mongo.find(Query.query(expired), Document.class, HOLDERS)) {
            var id = held.getString("_id");
            mutex.with(id, () -> {
                var current = holder(id);
                var deadline = current == null ? null : MongoDocuments.localDateTime(current.getDate("leaseDeadline"));
                if (deadline != null && deadline.isBefore(now) && !current.getBoolean(UNWOKEN, false)) {
                    if (stillNeedsIt.test(current.getString("processId"))) {
                        // Only while it is still its lock: a release does not wait for a mutex whose time ran out.
                        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)
                                        .and("processId").is(current.getString("processId"))
                                        .and("leaseDeadline").is(current.getDate("leaseDeadline"))),
                                new Update().set("leaseDeadline", MongoDocuments.bson(newLease())), HOLDERS);
                        return null;
                    }
                    log.warn("The lease on lock '{}' on '{}' expired; process {} loses it", current.getString("lockName"),
                            current.getString("lockKey"), current.getString("processId"));
                    reassignOrFree(current);
                }
                return null;
            });
        }
        // Outside the lock's mutex: a wake takes the process's own lock, and whoever has that may want this one.
        for (var held : mongo.find(Query.query(Criteria.where(UNWOKEN).is(true)), Document.class, HOLDERS)) {
            var grant = grantOf(held);
            try {
                wake.accept(grant);
            } catch (RuntimeException e) {
                if (EventFailures.isRetryable(e)) {
                    log.warn("Process {} holds lock '{}' on '{}' but could not be woken; the next pass tries again",
                            grant.processId(), grant.lockName(), grant.lockKey(), e);
                    continue;
                }
                // It can never be woken (its step is gone): its lease passes the lock on when it expires.
                log.error("Process {} holds lock '{}' on '{}' and cannot be woken", grant.processId(),
                        grant.lockName(), grant.lockKey(), e);
                woken(grant);
            }
        }
    }

    @Override
    public void woken(Grant grant) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id(grant.lockName(), grant.lockKey()))
                        .and("processId").is(grant.processId()).and("stepExecutionId").is(grant.stepExecutionId())
                        .and(UNWOKEN).is(true)),
                new Update().unset(UNWOKEN).set("leaseDeadline", MongoDocuments.bson(newLease())), HOLDERS);
    }

    private static Grant grantOf(Document holder) {
        return new Grant(holder.getString("lockName"), holder.getString("lockKey"), holder.getString("processId"),
                holder.getString("stepExecutionId"));
    }

    /**
     * Hands the lock to the earliest waiter (a {@link Grant}) or frees it if none wait; under the lock's mutex. The
     * waiter leaves the queue only once it holds the lock: a fault in between leaves it in both, never in neither,
     * and what it left in the queue goes when it gives the lock up.
     */
    private Optional<Grant> reassignOrFree(Document current) {
        var id = current.getString("_id");
        mongo.remove(Query.query(Criteria.where("lockId").is(id).and("processId").is(current.getString("processId"))), WAITERS);
        var next = mongo.findOne(Query.query(Criteria.where("lockId").is(id)).with(Sort.by("enqueuedAt", "seq")),
                Document.class, WAITERS);
        if (next == null) {
            mongo.remove(MongoDocuments.byId(id), HOLDERS);
            return Optional.empty();
        }
        var holder = holderDocument(id, current.getString("lockName"), current.getString("lockKey"),
                next.getString("processId"), next.getString("stepExecutionId")).append(UNWOKEN, true);
        mongo.save(holder, HOLDERS);
        mongo.remove(MongoDocuments.byId(next.getString("_id")), WAITERS);
        return Optional.of(grantOf(holder));
    }
}
