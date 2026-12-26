package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.ConcurrentProcessAccessException;
import io.mateu.workflow.application.out.MessageDeliveryRepository;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Message deliveries in MongoDB ({@code ec_message_delivery}). Written before the steps are completed, with no
 * transaction around the two: a crash in between leaves who the message was for, and its redelivery completes them.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoMessageDeliveryRepository implements MessageDeliveryRepository {

    static final String COLLECTION = "ec_message_delivery";

    final MongoTemplate mongo;

    public MongoMessageDeliveryRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public Optional<List<String>> takenBy(String deliveryKey) {
        return Optional.ofNullable(mongo.findById(deliveryKey, Document.class, COLLECTION))
                .map(found -> found.getList("takenBy", String.class, List.of()));
    }

    @Override
    public void take(String deliveryKey, List<String> stepExecutionIds, Instant now) {
        try {
            mongo.insert(new Document("_id", deliveryKey).append("takenBy", List.copyOf(stepExecutionIds))
                    .append("takenAt", MongoDocuments.bson(now)), COLLECTION);
        } catch (DuplicateKeyException takenMeanwhile) {
            throw new ConcurrentProcessAccessException("of step executions " + stepExecutionIds, takenMeanwhile);
        }
    }

    @Override
    public void forget(String deliveryKey) {
        mongo.remove(MongoDocuments.byId(deliveryKey), COLLECTION);
    }

    @Override
    public int purgeTakenBefore(Instant cutoff) {
        return (int) mongo.remove(Query.query(Criteria.where("takenAt").lt(MongoDocuments.bson(cutoff))), COLLECTION)
                .getDeletedCount();
    }
}
