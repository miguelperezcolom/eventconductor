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
        createIndexes(mongo);
        log.info("Workflow persistence: MongoDB database '{}'", mongo.getDb().getName());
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

        mongo.getCollection(MongoOutbox.COLLECTION).createIndex(Indexes.ascending("status", "claimUntil", "createdAt"));
        mongo.getCollection(MongoLogMessageRepository.COLLECTION).createIndex(Indexes.ascending("processId", "timestamp"));
        mongo.getCollection(MongoResourceRepository.COLLECTION).createIndex(Indexes.ascending("processId"));
        var receipts = mongo.getCollection(MongoEventReceiptRepository.COLLECTION);
        receipts.createIndex(Indexes.ascending("workflowId", "receivedAt"));
        receipts.createIndex(Indexes.ascending("flowKey", "receivedAt"));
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
