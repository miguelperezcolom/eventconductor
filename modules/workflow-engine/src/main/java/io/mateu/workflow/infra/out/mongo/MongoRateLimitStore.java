package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.ratelimit.RateLimitStore;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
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
            var expired = start == null || !now.isBefore(start.plus(period));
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
                .map(w -> MongoDocuments.localDateTime(w.getDate("start")).plus(period));
    }

    @Override
    public void defer(Deferred task) {
        try {
            mongo.insert(MongoDocuments.of(task.stepExecutionId(), task, "topic", task.topic(),
                    "priority", task.priority(), "deferredAt", task.deferredAt()), DEFERRED);
        } catch (org.springframework.dao.DuplicateKeyException already) {
            // putIfAbsent
        }
    }

    @Override
    public boolean hasDeferred(String topic) {
        return mongo.exists(Query.query(Criteria.where("topic").is(topic)), DEFERRED);
    }

    @Override
    public List<String> deferredTopics() {
        return mongo.findDistinct(new Query(), "topic", DEFERRED, String.class).stream().sorted().toList();
    }

    @Override
    public List<Deferred> deferred(String topic, int max) {
        if (max <= 0) {
            return List.of();
        }
        // Fair over all the topic's waiting tasks (see RateLimitStore#deferred): read whole, ordered in the heap.
        // The limiter only asks when the topic has a permit to give, about once per window.
        var waiting = mongo.find(Query.query(Criteria.where("topic").is(topic)), Document.class, DEFERRED)
                .stream().map(d -> MongoDocuments.read(d, Deferred.class)).toList();
        return RateLimitStore.fairOrder(waiting).stream().limit(max).toList();
    }

    @Override
    public boolean claim(String stepExecutionId) {
        return mongo.remove(MongoDocuments.byId(stepExecutionId), DEFERRED).getDeletedCount() > 0;
    }

    @Override
    public long deferredCount() {
        return mongo.count(new Query(), DEFERRED);
    }

}
