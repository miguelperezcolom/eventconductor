package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.InvocationRepository;
import io.mateu.workflow.application.sync.Invocation;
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
import java.util.Optional;

/**
 * Synchronous invocations in MongoDB ({@code ec_invocation}). The {@code (definition, idempotency key)} pair
 * is unique through a unique index on {@code key}: the insert that wins it runs the creation, and a creation
 * that fails takes its invocation back out.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoInvocationRepository implements InvocationRepository {

    static final String COLLECTION = "ec_invocation";

    final MongoTemplate mongo;

    public MongoInvocationRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    private static String key(String workflowDefinitionId, String idempotencyKey) {
        return workflowDefinitionId + "\u0000" + idempotencyKey;
    }

    private static Invocation read(Document document) {
        return MongoDocuments.read(document, Invocation.class);
    }

    @Override
    public Optional<Invocation> findById(String id) {
        return Optional.ofNullable(read(mongo.findById(id, Document.class, COLLECTION)));
    }

    @Override
    public Optional<Invocation> findByKey(String workflowDefinitionId, String idempotencyKey) {
        return Optional.ofNullable(read(mongo.findOne(Query.query(Criteria.where("key")
                .is(key(workflowDefinitionId, idempotencyKey))), Document.class, COLLECTION)));
    }

    @Override
    public Optional<Invocation> findByProcessId(String processId) {
        return Optional.ofNullable(read(mongo.findOne(Query.query(Criteria.where("processId").is(processId)),
                Document.class, COLLECTION)));
    }

    @Override
    public void createWith(Invocation invocation, Runnable creation) {
        try {
            mongo.insert(MongoDocuments.of(invocation.id(), invocation,
                    "key", key(invocation.workflowDefinitionId(), invocation.idempotencyKey()),
                    "processId", invocation.processId(), "expiresAt", invocation.expiresAt()), COLLECTION);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new DuplicateInvocationException("Idempotency key already used: " + invocation.idempotencyKey(), e);
        }
        try {
            creation.run();
        } catch (RuntimeException e) {
            mongo.remove(MongoDocuments.byId(invocation.id()), COLLECTION);
            throw e;
        }
    }

    public int deleteByProcessIds(Collection<String> processIds) {
        return (int) mongo.remove(Query.query(Criteria.where("processId").in(processIds)), COLLECTION).getDeletedCount();
    }

    @Override
    public int purgeExpired(LocalDateTime now) {
        return (int) mongo.remove(Query.query(Criteria.where("expiresAt").lt(MongoDocuments.bson(now))), COLLECTION)
                .getDeletedCount();
    }
}
