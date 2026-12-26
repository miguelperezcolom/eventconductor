package io.mateu.workflow.infra.out.mongo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.mongodb.core.MongoTemplate;

import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Filters;

/**
 * {@code workflow.persistence=mongo}: the engine's stores in MongoDB. The application brings
 * {@code spring-boot-starter-data-mongodb} and points {@code spring.mongodb.uri} at a database; the engine
 * creates the indexes its queries and its uniqueness rules need, idempotently, at startup — Mongo's
 * counterpart of the Flyway migrations of JPA mode.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@Slf4j
public class MongoPersistenceConfiguration {

    public MongoPersistenceConfiguration(MongoTemplate mongo, org.springframework.core.env.Environment environment) {
        var mode = environment.getProperty("workflow.mode", "embedded");
        if (!"embedded".equals(mode)) {
            throw new IllegalStateException("workflow.persistence=mongo runs in workflow.mode=embedded only, not '"
                    + mode + "': the distributed mode needs workflow.persistence=jpa");
        }
        durable(mongo, () -> mongo.getDb().runCommand(new org.bson.Document("hello", 1)));
        createIndexes(mongo);
        log.info("Workflow persistence: MongoDB database '{}' (write concern {})", mongo.getDb().getName(),
                mongo.getDb().getWriteConcern());
    }

    /**
     * What the engine writes with when the connection string does not say, given what the server says of itself
     * ({@code hello}): a write is acknowledged only when it survives the database crashing right after, since the
     * engine answers a start (201), a completion, a message once it is written.
     *
     * <ul>
     *   <li>A replica set, or a sharded cluster: {@code w:majority, j:true}. Its primary can lose anything less in a
     *       failover.</li>
     *   <li>A standalone server: {@code w:1, j:true}. It has no majority to wait for, and asked for one MongoDB 8.0
     *       answers before the journal is written, whatever {@code j} says: killed in that moment it loses
     *       acknowledged writes (72 of 160,000 over twelve kills; none with {@code w:1}). The chaos nightly saw a
     *       process created without one of its steps, which then ended COMPLETED around the gap.</li>
     * </ul>
     *
     * The driver's default ({@code w:1}, no journal) acknowledges a write that is only in memory.
     */
    static com.mongodb.WriteConcern durableOn(org.bson.Document hello) {
        boolean replicated = hello.containsKey("setName") || "isdbgrid".equals(hello.getString("msg"));
        return (replicated ? com.mongodb.WriteConcern.MAJORITY : com.mongodb.WriteConcern.W1).withJournal(true);
    }

    /** Sets {@link #durableOn} unless the connection string sets a write concern of its own ({@code w=}, {@code journal=}). */
    static void durable(MongoTemplate mongo, java.util.function.Supplier<org.bson.Document> hello) {
        var configured = mongo.getDb().getWriteConcern();
        if (com.mongodb.WriteConcern.ACKNOWLEDGED.equals(configured)) {
            var durable = durableOn(hello.get());
            // On the database factory, so the stores that write through the collections directly get it as well
            // as the template's own operations.
            if (mongo.getMongoDatabaseFactory() instanceof org.springframework.data.mongodb.core.MongoDatabaseFactorySupport<?> factory) {
                factory.setWriteConcern(durable);
            }
            mongo.setWriteConcern(durable);
        } else {
            log.info("Workflow persistence: MongoDB write concern {} as the connection string sets it", configured);
        }
    }

    static void createIndexes(MongoTemplate mongo) {
        var processes = mongo.getCollection(MongoProcessRepository.COLLECTION);
        processes.createIndex(Indexes.ascending("heldKey"), new IndexOptions().unique(true)
                .partialFilterExpression(Filters.exists("heldKey")).name("uk_process_held_key"));
        processes.createIndex(Indexes.ascending("businessKey"));
        processes.createIndex(Indexes.ascending("status", "workflowDefinitionId"));
        processes.createIndex(Indexes.ascending("parentStepExecutionId"));

        var steps = mongo.getCollection(MongoStepExecutionRepository.COLLECTION);
        steps.createIndex(Indexes.ascending("processId", "order"));
        steps.createIndex(Indexes.ascending("status", "deadlineAt"));
        steps.createIndex(Indexes.ascending("awaitingMessageName", "awaitingCorrelationKey"));
        // The relay's search for events a save staged and could not move to the outbox (MongoOutbox.STAGED).
        for (var staging : MongoOutbox.STAGING_COLLECTIONS) {
            mongo.getCollection(staging).createIndex(Indexes.ascending(MongoOutbox.STAGED + ".createdAt"),
                    new IndexOptions().sparse(true).name("ix_outbox_staged"));
        }

        mongo.getCollection(MongoOutbox.COLLECTION).createIndex(Indexes.ascending("status", "claimUntil", "createdAt"));
        mongo.getCollection(MongoLogMessageRepository.COLLECTION).createIndex(Indexes.ascending("processId", "timestamp"));
        mongo.getCollection(MongoResourceRepository.COLLECTION).createIndex(Indexes.ascending("processId"));
        var receipts = mongo.getCollection(MongoEventReceiptRepository.COLLECTION);
        receipts.createIndex(Indexes.ascending("workflowId", "receivedAt"));
        receipts.createIndex(Indexes.ascending("flowKey", "receivedAt"));
        var buffered = mongo.getCollection(MongoBufferedMessageRepository.COLLECTION);
        buffered.createIndex(Indexes.ascending("subscriptionKey", "receivedAt"));
        buffered.createIndex(Indexes.ascending("messageName", "receivedAt"));
        buffered.createIndex(Indexes.ascending("expiresAt"));
        mongo.getCollection(MongoMessageDeliveryRepository.COLLECTION).createIndex(Indexes.ascending("takenAt"));
        mongo.getCollection(MongoAiUsageRepository.COLLECTION).createIndex(Indexes.ascending("processId"));
        mongo.getCollection(MongoAiUsageRepository.COLLECTION).createIndex(Indexes.ascending("workflowDefinitionId", "recordedAt"));
        var updates = mongo.getCollection(MongoProcessUpdateRepository.COLLECTION);
        updates.createIndex(Indexes.ascending("key"), new IndexOptions().unique(true).name("uk_update_key"));
        updates.createIndex(Indexes.ascending("processId"));
        updates.createIndex(Indexes.ascending("expiresAt"));
        var invocations = mongo.getCollection(MongoInvocationRepository.COLLECTION);
        invocations.createIndex(Indexes.ascending("key"), new IndexOptions().unique(true).name("uk_invocation_key"));
        invocations.createIndex(Indexes.ascending("processId"));
        invocations.createIndex(Indexes.ascending("expiresAt"));
        mongo.getCollection(MongoBatchOperationRepository.COLLECTION).createIndex(Indexes.ascending("status", "running", "createdAt"));
        mongo.getCollection(MongoRateLimitStore.DEFERRED).createIndex(Indexes.ascending("topic", "priority", "deferredAt"));
        mongo.getCollection(MongoFlowControlStore.PENDING).createIndex(Indexes.ascending("keyId"));
        mongo.getCollection(MongoFlowControlStore.PENDING).createIndex(Indexes.ascending("dueAt"));
        mongo.getCollection(MongoLockService.HOLDERS).createIndex(Indexes.ascending("processId"));
        mongo.getCollection(MongoLockService.HOLDERS).createIndex(Indexes.ascending("leaseDeadline"));
        mongo.getCollection(MongoLockService.WAITERS).createIndex(Indexes.ascending("lockId", "enqueuedAt", "seq"));
        mongo.getCollection(MongoLockService.WAITERS).createIndex(Indexes.ascending("processId"));
    }
}
