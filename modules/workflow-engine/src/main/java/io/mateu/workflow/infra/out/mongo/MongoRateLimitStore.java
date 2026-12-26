package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.ratelimit.RateLimitStore;
import io.mateu.workflow.time.EngineClock;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * Rate-limit windows ({@code ec_rate_window}) and the tasks waiting for one ({@code ec_rate_deferred}) in
 * MongoDB, shared by every node. A permit is taken by a compare-and-set on the window document, retried when
 * another node won the race, so a window never hands out more permits than its limit.
 */
@Component
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoRateLimitStore implements RateLimitStore {

    static final String WINDOWS = "ec_rate_window";
    static final String DEFERRED = "ec_rate_deferred";

    /** Until when a claimed task is its claimer's; past it, it waits again. */
    static final String CLAIMED_UNTIL = "claimedUntil";

    /** How much a node that dies during a dispatch delays its task; renewed while the dispatch, and its worker, goes on. */
    long claimLeaseMs = 60_000;

    /** The dispatches under way here, each with the renewal of its claim. */
    private final java.util.Map<String, java.util.concurrent.Future<?>> dispatching = new java.util.concurrent.ConcurrentHashMap<>();

    final MongoTemplate mongo;

    public MongoRateLimitStore(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public boolean tryAcquire(String topic, int permits, Duration period, LocalDateTime now) {
        var windows = mongo.getCollection(WINDOWS);
        for (int attempt = 0; attempt < 50; attempt++) {
            var window = windows.find(new Document("_id", topic)).first();
            var start = window == null ? null : MongoDocuments.localDateTime(window.getDate("start"));
            var used = window == null ? 0 : window.getInteger("used", 0);
            var expired = start == null || EngineClock.elapsed(start, period, now);
            if (expired) {
                start = now;
                used = 0;
            }
            if (used >= permits) {
                return false;
            }
            var next = new Document("_id", topic).append("start", MongoDocuments.bson(start)).append("used", used + 1);
            try {
                if (window == null) {
                    windows.insertOne(next);
                    return true;
                }
                if (windows.replaceOne(window, next).getMatchedCount() > 0) {
                    return true;
                }
            } catch (com.mongodb.MongoWriteException raced) {
                // another node created the window first: read it again
            }
        }
        return false;
    }

    @Override
    public Optional<LocalDateTime> windowEnd(String topic, Duration period) {
        return Optional.ofNullable(mongo.getCollection(WINDOWS).find(new Document("_id", topic)).first())
                .map(w -> EngineClock.plus(MongoDocuments.localDateTime(w.getDate("start")), period));
    }

    @Override
    public void defer(Deferred task) {
        stopRenewing(task.stepExecutionId());
        try {
            mongo.insert(MongoDocuments.of(task.stepExecutionId(), task, "topic", task.topic(),
                    "priority", task.priority(), "deferredAt", task.deferredAt()), DEFERRED);
        } catch (org.springframework.dao.DuplicateKeyException already) {
            // putIfAbsent; a dispatch that failed gives back the task it had claimed
            mongo.updateFirst(MongoDocuments.byId(task.stepExecutionId()), new Update().unset(CLAIMED_UNTIL), DEFERRED);
        }
    }

    @Override
    public boolean hasDeferred(String topic) {
        return mongo.exists(Query.query(waiting().and("topic").is(topic)), DEFERRED);
    }

    @Override
    public List<String> deferredTopics() {
        return mongo.findDistinct(Query.query(waiting()), "topic", DEFERRED, String.class).stream().sorted().toList();
    }

    @Override
    public List<Deferred> deferred(String topic, int max) {
        if (max <= 0) {
            return List.of();
        }
        // Fair over all the topic's waiting tasks (see RateLimitStore#deferred): read whole, ordered in the heap.
        // The limiter only asks when the topic has a permit to give, about once per window.
        var waiting = mongo.find(Query.query(waiting().and("topic").is(topic)), Document.class, DEFERRED)
                .stream().map(d -> MongoDocuments.read(d, Deferred.class)).toList();
        return RateLimitStore.fairOrder(waiting).stream().limit(max).toList();
    }

    /**
     * Sets the task aside rather than removing it: removed before the dispatch, and with no transaction around the
     * two, a node that died in between left a step neither waiting nor dispatched, for good.
     */
    @Override
    public boolean claim(String stepExecutionId) {
        boolean claimed = mongo.updateFirst(Query.query(waiting().and("_id").is(stepExecutionId)),
                Update.update(CLAIMED_UNTIL, new Date(System.currentTimeMillis() + claimLeaseMs)), DEFERRED)
                .getModifiedCount() > 0;
        if (claimed) {
            dispatching.put(stepExecutionId, MongoLeases.renewing(claimLeaseMs, "held-back task " + stepExecutionId,
                    () -> mongo.updateFirst(Query.query(Criteria.where("_id").is(stepExecutionId).and(CLAIMED_UNTIL).ne(null)),
                            Update.update(CLAIMED_UNTIL, new Date(System.currentTimeMillis() + claimLeaseMs)), DEFERRED)));
        }
        return claimed;
    }

    private void stopRenewing(String stepExecutionId) {
        var renewal = dispatching.remove(stepExecutionId);
        if (renewal != null) {
            renewal.cancel(false);
        }
    }

    @Override
    public void dispatched(String stepExecutionId) {
        stopRenewing(stepExecutionId);
        mongo.remove(MongoDocuments.byId(stepExecutionId), DEFERRED);
    }

    /** Claimed by nobody, or by a node that did not get to dispatch it. */
    private static Criteria waiting() {
        // $not: absent matches too.
        return Criteria.where(CLAIMED_UNTIL).not().gt(new Date());
    }

    @Override
    public long deferredCount() {
        return mongo.count(Query.query(waiting()), DEFERRED);
    }

}
