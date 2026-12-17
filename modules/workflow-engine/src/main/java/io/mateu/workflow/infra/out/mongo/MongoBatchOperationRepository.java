package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.BatchOperationRepository;
import io.mateu.workflow.domain.batch.BatchOperation;
import io.mateu.workflow.domain.batch.BatchOperationStatus;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Batch operations in MongoDB ({@code ec_batch_operation}). A cancel always wins over the progress a runner
 * saves after it: progress is written only where the stored row is not cancelled, as the JPA store's
 * conditional update.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoBatchOperationRepository implements BatchOperationRepository {

    static final String COLLECTION = "ec_batch_operation";
    private static final String CANCELLED = BatchOperationStatus.CANCELLED.name();
    private static final List<String> ACTIVE = java.util.Arrays.stream(BatchOperationStatus.values())
            .filter(BatchOperationStatus::isActive).map(Enum::name).toList();

    final MongoTemplate mongo;

    public MongoBatchOperationRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    private static Document document(BatchOperation operation) {
        return MongoDocuments.of(operation.id(), operation, "status", operation.status(),
                "running", operation.status() == BatchOperationStatus.RUNNING ? 0 : 1, "createdAt", operation.createdAt());
    }

    private static BatchOperation read(Document document) {
        return MongoDocuments.read(document, BatchOperation.class);
    }

    @Override
    public void create(BatchOperation operation) {
        mongo.save(document(operation), COLLECTION);
    }

    @Override
    public Optional<BatchOperation> findById(String id) {
        return Optional.ofNullable(read(mongo.findById(id, Document.class, COLLECTION)));
    }

    @Override
    public List<BatchOperation> findRecent(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return mongo.find(new Query().with(Sort.by(Sort.Direction.DESC, "createdAt")).limit(limit), Document.class, COLLECTION)
                .stream().map(MongoBatchOperationRepository::read).toList();
    }

    @Override
    public Optional<BatchOperation> findNextActive() {
        return Optional.ofNullable(read(mongo.findOne(Query.query(Criteria.where("status").in(ACTIVE))
                .with(Sort.by("running", "createdAt")), Document.class, COLLECTION)));
    }

    @Override
    public BatchOperationStatus saveProgress(BatchOperation operation) {
        var replaced = mongo.getCollection(COLLECTION).replaceOne(
                new Document("_id", operation.id()).append("status", new Document("$ne", CANCELLED)),
                document(operation), new com.mongodb.client.model.ReplaceOptions().upsert(false));
        if (replaced.getMatchedCount() > 0) {
            return operation.status();
        }
        var stored = findById(operation.id()).orElse(null);
        if (stored == null) {
            create(operation);
            return operation.status();
        }
        // Cancelled meanwhile: keep the cancel, record the progress made until then.
        var kept = new BatchOperation(operation.id(), operation.type(), operation.filter(), operation.parameters(),
                BatchOperationStatus.CANCELLED, operation.matched(), operation.succeeded(), operation.failed(),
                operation.skipped(), operation.skippedByReason(), operation.cursor(), operation.errors(),
                operation.caller(), operation.createdAt(), operation.startedAt(), stored.finishedAt(),
                operation.updatedAt(), stored.failure());
        mongo.save(document(kept), COLLECTION);
        return BatchOperationStatus.CANCELLED;
    }

    @Override
    public boolean cancel(String id, LocalDateTime at) {
        var stored = mongo.findOne(Query.query(Criteria.where("_id").is(id).and("status").in(ACTIVE)), Document.class, COLLECTION);
        if (stored == null) {
            return false;
        }
        var op = read(stored);
        var cancelled = new BatchOperation(op.id(), op.type(), op.filter(), op.parameters(),
                BatchOperationStatus.CANCELLED, op.matched(), op.succeeded(), op.failed(),
                op.skipped(), op.skippedByReason(), op.cursor(), op.errors(), op.caller(),
                op.createdAt(), op.startedAt(), at, at, null);
        return mongo.getCollection(COLLECTION).replaceOne(
                new Document("_id", id).append("status", new Document("$in", ACTIVE)), document(cancelled))
                .getMatchedCount() > 0;
    }
}
