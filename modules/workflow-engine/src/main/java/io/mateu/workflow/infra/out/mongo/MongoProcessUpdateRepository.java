package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.ProcessUpdateRepository;
import io.mateu.workflow.application.updates.ProcessUpdate;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Process updates in MongoDB ({@code ec_process_update}). The {@code (process, idempotency key)} pair is
 * unique through a unique index on {@code key}, as the database's constraint in JPA mode.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoProcessUpdateRepository implements ProcessUpdateRepository {

    static final String COLLECTION = "ec_process_update";

    final MongoTemplate mongo;

    public MongoProcessUpdateRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    private static String key(String processId, String idempotencyKey) {
        return processId + "\u0000" + idempotencyKey;
    }

    private static Document document(ProcessUpdate update) {
        return MongoDocuments.of(update.id(), update, "key", key(update.processId(), update.idempotencyKey()),
                "processId", update.processId(), "expiresAt", update.expiresAt());
    }

    private static ProcessUpdate read(Document document) {
        return MongoDocuments.read(document, ProcessUpdate.class);
    }

    @Override
    public Optional<ProcessUpdate> findById(String id) {
        return Optional.ofNullable(read(mongo.findById(id, Document.class, COLLECTION)));
    }

    @Override
    public Optional<ProcessUpdate> findByKey(String processId, String idempotencyKey) {
        return Optional.ofNullable(read(mongo.findOne(Query.query(Criteria.where("key").is(key(processId, idempotencyKey))),
                Document.class, COLLECTION)));
    }

    @Override
    public List<ProcessUpdate> findByProcessId(String processId) {
        return mongo.find(Query.query(Criteria.where("processId").is(processId)), Document.class, COLLECTION).stream()
                .map(MongoProcessUpdateRepository::read)
                .sorted(Comparator.comparing(ProcessUpdate::requestedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(ProcessUpdate::completedAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    @Override
    public List<ProcessUpdate> findFinishedAmong(Collection<String> ids) {
        return mongo.find(Query.query(Criteria.where("_id").in(ids)), Document.class, COLLECTION).stream()
                .map(MongoProcessUpdateRepository::read).filter(ProcessUpdate::isFinal).toList();
    }

    @Override
    public void insert(ProcessUpdate update) {
        try {
            mongo.insert(document(update), COLLECTION);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new DuplicateUpdateException("Idempotency key already used: " + update.idempotencyKey(), e);
        }
    }

    @Override
    public void save(ProcessUpdate update) {
        mongo.save(document(update), COLLECTION);
    }

    /** Serialised in this JVM; the process lock the callers hold is what serialises them across nodes. */
    @Override
    public synchronized void inTransaction(Runnable work) {
        work.run();
    }

    @Override
    public synchronized int expireKeys(LocalDateTime now) {
        var expired = mongo.find(Query.query(Criteria.where("expiresAt").lt(MongoDocuments.bson(now))), Document.class, COLLECTION)
                .stream().map(MongoProcessUpdateRepository::read).toList();
        expired.forEach(update -> save(new ProcessUpdate(update.id(), update.processId(), update.workflowDefinitionId(),
                update.name(), update.id(), update.requestHash(), update.payload(), update.status(), update.result(),
                update.error(), update.requestedBy(), update.withStart(), update.requestedAt(), update.completedAt(), null)));
        return expired.size();
    }

    @Override
    public int deleteByProcessIds(Collection<String> processIds) {
        return (int) mongo.remove(Query.query(Criteria.where("processId").in(processIds)), COLLECTION).getDeletedCount();
    }
}
