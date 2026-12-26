package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.BufferedMessageRepository;
import io.mateu.workflow.domain.aggregates.BufferedMessage;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** Buffered messages in MongoDB ({@code ec_buffered_message}); a take is one findAndRemove, so two never get one. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoBufferedMessageRepository implements BufferedMessageRepository {

    static final String COLLECTION = "ec_buffered_message";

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

    @Override
    public Optional<BufferedMessage> take(String subscriptionKey, Instant receivedAfter, Instant now,
                                          Predicate<BufferedMessage> mayTake) {
        var query = Query.query(Criteria.where("subscriptionKey").is(subscriptionKey)
                        .and("receivedAt").gte(MongoDocuments.bson(receivedAfter))
                        .and("expiresAt").gt(MongoDocuments.bson(now)))
                .with(Sort.by(Sort.Direction.DESC, "receivedAt"));
        for (var candidate : mongo.find(query, Document.class, COLLECTION)) {
            if (!mayTake.test(MongoDocuments.read(candidate, BufferedMessage.class))) {
                continue;
            }
            // The remove is the claim: of two takers exactly one gets the document, the other looks at the next.
            var taken = mongo.findAndRemove(Query.query(Criteria.where("_id").is(candidate.get("_id"))),
                    Document.class, COLLECTION);
            if (taken != null) {
                return Optional.of(MongoDocuments.read(taken, BufferedMessage.class));
            }
        }
        return Optional.empty();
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
