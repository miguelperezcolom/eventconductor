package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.BufferedMessageRepository;
import io.mateu.workflow.domain.aggregates.BufferedMessage;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Buffered messages in MongoDB ({@code ec_buffered_message}). Taking one is a write of its own, with no transaction to
 * put it and the completed step in. So the message is first set aside for the step, then the step is stored naming the
 * message ({@code StepExecution.takenMessageId}), then the message is removed. A node that dies on the way leaves it
 * set aside: the same step has it back at once when its event is delivered again, and any other step after
 * {@link #CLAIM_MS} — unless the step that had it was stored, which is what the name on it tells.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoBufferedMessageRepository implements BufferedMessageRepository {

    static final String COLLECTION = "ec_buffered_message";

    /** The step execution a message is set aside for, and until when no other one may have it. */
    static final String CLAIMED_BY = "claimedBy";
    static final String CLAIMED_UNTIL = "claimedUntil";
    static final long CLAIM_MS = 60_000;

    final MongoTemplate mongo;

    public MongoBufferedMessageRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public void save(BufferedMessage message) {
        mongo.insert(MongoDocuments.of(message.id(), message, "subscriptionKey", message.subscriptionKey(),
                "messageName", message.messageName(), "receivedAt", message.receivedAt(),
                "expiresAt", message.expiresAt()), COLLECTION);
    }

    /**
     * What a message set aside is found by. Not its own key: a node of a version before messages were set aside would
     * take it, as it takes whatever is under the key.
     */
    private static String claimedKey(String subscriptionKey) {
        return "claimed:" + subscriptionKey;
    }

    private static Criteria freeFor(String takerId) {
        return new Criteria().orOperator(Criteria.where(CLAIMED_BY).is(null), Criteria.where(CLAIMED_BY).is(takerId),
                Criteria.where(CLAIMED_UNTIL).lte(new Date()));
    }

    @Override
    public Optional<BufferedMessage> find(String takerId, String subscriptionKey, Instant receivedAfter, Instant now,
                                          Predicate<BufferedMessage> mayTake) {
        var query = Query.query(Criteria.where("subscriptionKey").in(subscriptionKey, claimedKey(subscriptionKey))
                        .and("receivedAt").gte(MongoDocuments.bson(receivedAfter))
                        .and("expiresAt").gt(MongoDocuments.bson(now))
                        .andOperator(freeFor(takerId)))
                .with(Sort.by(Sort.Direction.DESC, "receivedAt"));
        for (var candidate : mongo.find(query, Document.class, COLLECTION)) {
            if (wasUsed(candidate)) {
                mongo.remove(MongoDocuments.byId(candidate.getString("_id")), COLLECTION);
                continue;
            }
            var message = MongoDocuments.read(candidate, BufferedMessage.class);
            if (mayTake.test(message)) {
                return Optional.of(message);
            }
        }
        return Optional.empty();
    }

    /** Whether the step it was set aside for was stored as completed by it, and only the removal is missing. */
    private boolean wasUsed(Document message) {
        var taker = message.getString(CLAIMED_BY);
        var step = taker == null ? null : mongo.findById(taker, Document.class, MongoStepExecutionRepository.COLLECTION);
        return step != null && message.getString("_id").equals(MongoDocuments.tree(step.getString(MongoDocuments.JSON))
                .path("takenMessageId").asText(null));
    }

    @Override
    public boolean claim(BufferedMessage message, String takerId) {
        return mongo.updateFirst(Query.query(Criteria.where("_id").is(message.id()).andOperator(freeFor(takerId))),
                new Update().set(CLAIMED_BY, takerId).set(CLAIMED_UNTIL, new Date(System.currentTimeMillis() + CLAIM_MS))
                        .set("subscriptionKey", claimedKey(message.subscriptionKey())), COLLECTION).getMatchedCount() > 0;
    }

    @Override
    public void used(BufferedMessage message) {
        mongo.remove(MongoDocuments.byId(message.id()), COLLECTION);
    }

    @Override
    public void release(BufferedMessage message) {
        mongo.updateFirst(MongoDocuments.byId(message.id()), new Update().unset(CLAIMED_BY).unset(CLAIMED_UNTIL)
                .set("subscriptionKey", message.subscriptionKey()), COLLECTION);
    }

    @Override
    public List<BufferedMessage> recent(int limit, String messageName) {
        if (limit <= 0) {
            return List.of();
        }
        var query = messageName == null ? new Query() : Query.query(Criteria.where("messageName").is(messageName));
        return mongo.find(query.with(Sort.by(Sort.Direction.DESC, "receivedAt")).limit(limit), Document.class, COLLECTION)
                .stream().map(d -> MongoDocuments.read(d, BufferedMessage.class)).toList();
    }

    @Override
    public int purgeExpired(Instant now) {
        return (int) mongo.remove(Query.query(Criteria.where("expiresAt").lte(MongoDocuments.bson(now))), COLLECTION)
                .getDeletedCount();
    }
}
