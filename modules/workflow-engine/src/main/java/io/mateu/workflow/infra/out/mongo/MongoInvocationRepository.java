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
        var document = mongo.findOne(Query.query(Criteria.where("key")
                .is(key(workflowDefinitionId, idempotencyKey))), Document.class, COLLECTION);
        return document == null || abandoned(document) ? Optional.empty() : Optional.of(read(document));
    }

    /** Since when the invocation's process is being created; gone once it is. */
    static final String CREATING = "creatingSince";
    /** Longer than any creation takes: past it, the node that was at it is gone. */
    static final long CREATION_MS = 60_000;

    /**
     * Whether the node that reserved this key died before it created the process: then the key answers for
     * nothing, and a retry with it must start the process. Taken out, so that retry can have it.
     */
    private boolean abandoned(Document document) {
        var since = document.getDate(CREATING);
        if (since == null || System.currentTimeMillis() - since.getTime() < CREATION_MS
                || mongo.exists(MongoDocuments.byId(document.getString("processId")), MongoProcessRepository.COLLECTION)) {
            return false;
        }
        mongo.remove(Query.query(Criteria.where("_id").is(document.getString("_id")).and(CREATING).is(since)), COLLECTION);
        return true;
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
                    "processId", invocation.processId(), "expiresAt", invocation.expiresAt(),
                    CREATING, new java.util.Date()), COLLECTION);
        } catch (org.springframework.dao.DuplicateKeyException e) {
            throw new DuplicateInvocationException("Idempotency key already used: " + invocation.idempotencyKey(), e);
        }
        try {
            creation.run();
        } catch (RuntimeException e) {
            giveUp(invocation, e);
            throw e;
        }
        created(invocation);
    }

    private void created(Invocation invocation) {
        mongo.getCollection(COLLECTION).updateOne(new Document("_id", invocation.id()),
                new Document("$unset", new Document(CREATING, "")));
    }

    /**
     * The creation failed. Before the process was stored, the key goes back; after it — its first steps run inside
     * the creation, and one of them failed — the process is there and the key is its own: given back, the caller's
     * retry would start another. When neither can be told the key is kept, and answers as {@link #abandoned} says.
     */
    private void giveUp(Invocation invocation, RuntimeException failure) {
        try {
            if (mongo.exists(MongoDocuments.byId(invocation.processId()), MongoProcessRepository.COLLECTION)) {
                created(invocation);
            } else {
                mongo.remove(MongoDocuments.byId(invocation.id()), COLLECTION);
            }
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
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
