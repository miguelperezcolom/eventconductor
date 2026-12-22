package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.EventReceiptRepository;
import io.mateu.workflow.domain.aggregates.EventReceipt;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/** The inbound path's idempotency records, in MongoDB ({@code ec_event_receipt}); the first write of a key wins. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoEventReceiptRepository implements EventReceiptRepository {

    static final String COLLECTION = "ec_event_receipt";

    final MongoTemplate mongo;

    public MongoEventReceiptRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public boolean exists(String receiptKey) {
        return mongo.exists(MongoDocuments.byId(receiptKey), COLLECTION);
    }

    @Override
    public void save(EventReceipt receipt) {
        try {
            mongo.insert(MongoDocuments.of(receipt.receiptKey(), receipt, "workflowId", receipt.workflowId(),
                    "flowKey", receipt.flowKey(), "receivedAt", receipt.receivedAt()), COLLECTION);
        } catch (org.springframework.dao.DuplicateKeyException alreadyThere) {
            // putIfAbsent: the first receipt of a key is the one kept.
        }
    }

    @Override
    public List<EventReceipt> recent(int limit, String workflowId) {
        var query = workflowId == null ? new Query() : Query.query(Criteria.where("workflowId").is(workflowId));
        return read(query, limit);
    }

    @Override
    public List<EventReceipt> recentOfFlowKey(int limit, String workflowId, String flowKey) {
        var criteria = Criteria.where("flowKey").is(flowKey);
        if (workflowId != null) {
            criteria = criteria.and("workflowId").is(workflowId);
        }
        return read(Query.query(criteria), limit);
    }

    private List<EventReceipt> read(Query query, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return mongo.find(query.with(Sort.by(Sort.Direction.DESC, "receivedAt")).limit(limit), Document.class, COLLECTION)
                .stream().map(d -> MongoDocuments.read(d, EventReceipt.class)).toList();
    }

    @Override
    public int purgeReceivedBefore(Instant cutoff) {
        return (int) mongo.remove(Query.query(Criteria.where("receivedAt").lt(MongoDocuments.bson(cutoff))), COLLECTION)
                .getDeletedCount();
    }
}
