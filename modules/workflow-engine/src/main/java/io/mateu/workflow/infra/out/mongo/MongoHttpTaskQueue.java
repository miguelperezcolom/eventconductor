package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.httpworkers.HttpTask;
import io.mateu.workflow.application.httpworkers.HttpTaskQueue;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * The HTTP workers' task queue in MongoDB ({@code ec_http_task}), shared by every node and kept across
 * restarts: a task offered and not yet answered is still there for a worker to claim after the engine
 * restarts. Every change is a compare-and-set on the document's {@code rev}, so two nodes never lease the
 * same task and a stale lease token never touches it — the JDBC queue's row locks.
 */
public class MongoHttpTaskQueue implements HttpTaskQueue {

    static final String COLLECTION = "ec_http_task";

    final MongoTemplate mongo;

    public MongoHttpTaskQueue(MongoTemplate mongo) {
        this.mongo = mongo;
        var tasks = mongo.getCollection(COLLECTION);
        tasks.createIndex(com.mongodb.client.model.Indexes.ascending("topic", "cancelled", "priority", "createdAt"));
        tasks.createIndex(com.mongodb.client.model.Indexes.ascending("createdAt"));
    }

    private static Document document(HttpTask task) {
        return new Document("_id", task.id())
                // Who the process runs for is not queued, as in the JDBC queue: HttpTaskService fills it in on lease.
                .append(MongoDocuments.JSON, MongoDocuments.toJson(task.withInitiator(null)))
                .append("rev", UUID.randomUUID().toString())
                .append("topic", task.topic())
                .append("priority", task.priority())
                .append("createdAt", MongoDocuments.bson(task.createdAt()))
                .append("leaseUntil", MongoDocuments.bson(task.leaseUntil()))
                .append("cancelled", task.cancelled());
    }

    private static HttpTask read(Document document) {
        return MongoDocuments.read(document, HttpTask.class);
    }

    private Document stored(String id) {
        return mongo.getCollection(COLLECTION).find(new Document("_id", id)).first();
    }

    /** Replaces {@code current} with {@code next} if nobody changed it meanwhile. */
    private boolean replace(Document current, HttpTask next) {
        return mongo.getCollection(COLLECTION)
                .replaceOne(new Document("_id", current.get("_id")).append("rev", current.get("rev")), document(next))
                .getMatchedCount() > 0;
    }

    private boolean deleteIfUnchanged(Document current) {
        return mongo.getCollection(COLLECTION)
                .deleteOne(new Document("_id", current.get("_id")).append("rev", current.get("rev")))
                .getDeletedCount() > 0;
    }

    /** Applies {@code change} (null: leave it) until it lands on an unchanged document; the task written, or null. */
    private HttpTask update(String id, UnaryOperator<HttpTask> change) {
        for (int attempt = 0; attempt < 100; attempt++) {
            var current = stored(id);
            if (current == null) {
                return null;
            }
            var next = change.apply(read(current));
            if (next == null) {
                return null;
            }
            if (replace(current, next)) {
                return next;
            }
        }
        throw new IllegalStateException("HTTP task " + id + " kept changing under this update");
    }

    @Override
    public boolean offer(HttpTask task) {
        for (int attempt = 0; attempt < 100; attempt++) {
            var current = stored(task.id());
            if (current == null) {
                try {
                    mongo.getCollection(COLLECTION).insertOne(document(task));
                    return true;
                } catch (com.mongodb.MongoWriteException raced) {
                    continue;
                }
            }
            if (read(current).attemptOrZero() >= task.attemptOrZero()) {
                return false;
            }
            if (replace(current, task)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public List<HttpTask> claim(Collection<String> topics, int max, String workerId, LocalDateTime now,
                                LocalDateTime leaseUntil) {
        var claimed = new ArrayList<HttpTask>();
        if (max <= 0 || topics.isEmpty()) {
            return claimed;
        }
        var free = new Criteria().orOperator(Criteria.where("leaseUntil").is(null),
                Criteria.where("leaseUntil").lte(MongoDocuments.bson(now)));
        var candidates = mongo.find(Query.query(Criteria.where("topic").in(topics).and("cancelled").is(false)
                        .andOperator(free))
                .with(Sort.by(Sort.Order.desc("priority"), Sort.Order.asc("createdAt")))
                .limit(max * 4), Document.class, COLLECTION);
        for (var candidate : candidates) {
            if (claimed.size() >= max) {
                break;
            }
            var task = read(candidate);
            if (task.cancelled() || task.leasedAt(now)) {
                continue;
            }
            var leased = task.leased(workerId, HttpTaskService.newLeaseToken(), leaseUntil);
            if (replace(candidate, leased)) {
                claimed.add(leased);
            }
        }
        return claimed;
    }

    @Override
    public Optional<HttpTask> find(String id) {
        return Optional.ofNullable(stored(id)).map(MongoHttpTaskQueue::read);
    }

    @Override
    public boolean extend(String id, String leaseToken, LocalDateTime until) {
        return update(id, task -> task.cancelled() || !Objects.equals(leaseToken, task.leaseToken())
                ? null : task.withLeaseUntil(until)) != null;
    }

    @Override
    public void release(String id, String leaseToken) {
        update(id, task -> Objects.equals(leaseToken, task.leaseToken()) ? task.withLeaseUntil(null) : null);
    }

    @Override
    public boolean remove(String id, Integer attempt) {
        for (int i = 0; i < 100; i++) {
            var current = stored(id);
            if (current == null) {
                return false;
            }
            var task = read(current);
            if (attempt != null && task.attempt() != null && !attempt.equals(task.attempt())) {
                return false;
            }
            if (deleteIfUnchanged(current)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public CancelOutcome cancel(String id, Integer attempt, LocalDateTime now) {
        for (int i = 0; i < 100; i++) {
            var current = stored(id);
            if (current == null) {
                return CancelOutcome.ABSENT;
            }
            var task = read(current);
            if (attempt != null && task.attempt() != null && task.attempt() > attempt) {
                return CancelOutcome.ABSENT; // a later dispatch than the cancelled one
            }
            if (task.leasedAt(now)) {
                if (replace(current, task.markedCancelled())) {
                    return CancelOutcome.FLAGGED;
                }
            } else if (deleteIfUnchanged(current)) {
                return CancelOutcome.REMOVED;
            }
        }
        return CancelOutcome.ABSENT;
    }

    @Override
    public int purge(LocalDateTime now) {
        var cancelledAndFree = Criteria.where("cancelled").is(true).orOperator(
                Criteria.where("leaseUntil").is(null), Criteria.where("leaseUntil").lte(MongoDocuments.bson(now)));
        return (int) mongo.remove(Query.query(cancelledAndFree), COLLECTION).getDeletedCount();
    }

    @Override
    public List<HttpTask> queuedBefore(LocalDateTime before, String afterId, int max) {
        if (max <= 0) {
            return List.of();
        }
        var old = Criteria.where("createdAt").lt(MongoDocuments.bson(before));
        if (afterId != null) {
            old = old.and("_id").gt(afterId);
        }
        return mongo.find(Query.query(old).with(Sort.by(Sort.Order.asc("_id"))).limit(max), Document.class, COLLECTION)
                .stream().map(MongoHttpTaskQueue::read).toList();
    }

    @Override
    public Counts counts(LocalDateTime now) {
        var leased = mongo.count(Query.query(Criteria.where("leaseUntil").gt(MongoDocuments.bson(now))), COLLECTION);
        var available = mongo.count(Query.query(Criteria.where("cancelled").is(false).orOperator(
                Criteria.where("leaseUntil").is(null), Criteria.where("leaseUntil").lte(MongoDocuments.bson(now)))), COLLECTION);
        return new Counts(available, leased);
    }
}
