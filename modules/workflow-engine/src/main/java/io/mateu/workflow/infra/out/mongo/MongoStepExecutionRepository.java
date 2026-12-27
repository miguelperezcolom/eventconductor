package io.mateu.workflow.infra.out.mongo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Step executions in MongoDB ({@code ec_step_execution}), queried by the fields the memory store filters on
 * and sealed as JPA seals them: variables, the rendered agent request, a forEach's scope, collected output
 * and item label.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoStepExecutionRepository implements StepExecutionRepository {

    static final String COLLECTION = "ec_step_execution";
    private static final List<String> SEALED_BLOBS = List.of("agentRequest", "scopeJson", "outputJson", "itemLabel");
    private static final List<String> LIVE = List.of(StepExecutionStatus.PENDING.name(), StepExecutionStatus.RUNNING.name());

    /** On a live step with no deadline: whether a worker owes it an answer, for {@link #countStalled}. */
    static final String AWAITS_WORKER = "awaitsWorker";
    /** The step types {@code StepExecutionDBRepository#countStalled} counts. */
    private static final Set<String> AWAITING_A_WORKER = Set.of(StepType.ACTION.name(), StepType.RULE.name(),
            StepType.HTTP_CALL.name(), StepType.LLM_CALL.name());

    final MongoTemplate mongo;
    final MongoIdentityMap<StepExecution> identities = new MongoIdentityMap<>(StepExecution::storeStamp, StepExecution::getStoreStamp);
    private final java.util.concurrent.atomic.AtomicInteger saves = new java.util.concurrent.atomic.AtomicInteger();
    final MongoOutbox outbox;

    VariableProtection protection = VariableProtection.none();

    public MongoStepExecutionRepository(MongoTemplate mongo, MongoOutbox outbox) {
        this.mongo = mongo;
        this.outbox = outbox;
    }

    @Autowired(required = false)
    void protection(VariableProtection protection) {
        this.protection = protection;
    }

    @Override
    public boolean sharesInstances() {
        return true;
    }

    @Override
    public Optional<StepExecution> findById(String id) {
        return Optional.ofNullable(mongo.findById(id, Document.class, COLLECTION)).map(this::read);
    }

    @Override
    public String save(StepExecution stepExecution) {
        return save(stepExecution, identities.over(stepExecution.id(), stepExecution));
    }

    @Override
    public String saveIfUnchanged(StepExecution stepExecution) {
        return save(stepExecution, identities.unchanged(stepExecution));
    }

    private String save(StepExecution stepExecution, java.util.Collection<String> over) {
        var events = stepExecution.popEvents();
        var sensitive = protection.policies().ofProcessId(stepExecution.getProcessId());
        ObjectNode node = MongoDocuments.tree(stepExecution);
        node.remove("variables");
        for (var field : SEALED_BLOBS) {
            if (node.hasNonNull(field)) {
                node.put(field, protection.sealBlob(node.get(field).asText(), sensitive));
            }
        }
        var document = new Document("_id", stepExecution.id());
        document.put(MongoDocuments.JSON, node.toString());
        document.put("variables", protection.variablesJson(stepExecution.getVariables(), sensitive));
        document.put("processId", stepExecution.getProcessId());
        document.put("status", stepExecution.getStatus() == null ? null : stepExecution.getStatus().name());
        document.put("order", stepExecution.getOrder());
        document.put("deadlineAt", MongoDocuments.bson(stepExecution.getDeadlineAt()));
        document.put("awaitingMessageName", stepExecution.getAwaitingMessageName());
        document.put("awaitingCorrelationKey", stepExecution.getAwaitingCorrelationKey());
        if (hasNoDeadline(stepExecution)) {
            document.put(AWAITS_WORKER, awaitsWorker(stepExecution));
            document.put("startedAt", MongoDocuments.bson(stepExecution.getStartedAt()));
        }
        var staged = outbox.stage(events, sensitive);
        var before = identities.saving(stepExecution.id(), stepExecution, document);
        try {
            outbox.write(COLLECTION, document, staged, over);
        } catch (RuntimeException e) {
            // Not written, or not known to be: the instance in hand may carry changes the database does not have,
            // and must not be handed out as if it were stored. The next read takes what the database holds.
            identities.notSaved(stepExecution.id(), stepExecution, before);
            throw e;
        }
        if (saves.incrementAndGet() % 1000 == 0) {
            identities.sweep();
        }
        outbox.release(COLLECTION, stepExecution.id(), staged, events);
        return stepExecution.id();
    }

    StepExecution read(Document document) {
        return identities.read(document, this::decode);
    }

    /**
     * For the queries over several processes: one whose values cannot be opened is listed with them still sealed
     * (a view shows them masked) instead of failing the whole query. Whoever acts on it reads it by its id.
     */
    private StepExecution listed(Document document) {
        try {
            return read(document);
        } catch (io.mateu.workflow.crypto.VariableDecryptionException e) {
            return decode(document, protection.toShow()); // and not kept as the instance of its document
        }
    }

    private StepExecution decode(Document document) {
        return decode(document, protection);
    }

    private StepExecution decode(Document document, VariableProtection protection) {
        if (io.mateu.workflow.crypto.SensitivePayloads.containsSealed(document.getString("variables"))) {
            protection.policies().sealedValueSeen(document.getString("processId"));
        }
        ObjectNode node = MongoDocuments.tree(document.getString(MongoDocuments.JSON));
        for (var field : SEALED_BLOBS) {
            if (node.hasNonNull(field)) {
                node.put(field, "itemLabel".equals(field)
                        ? protection.label(node.get(field).asText(), node.path("stepJson").asText(null), document.getString("processId"))
                        : protection.openBlob(node.get(field).asText()));
            }
        }
        node.set("variables", MongoDocuments.node(protection.variablesFromJson(document.getString("variables"))));
        return MongoDocuments.treeToValue(node, StepExecution.class);
    }

    /** A step execution looked at and not acted on: found even when its values cannot be opened. */
    Optional<StepExecution> look(String id) {
        return Optional.ofNullable(mongo.findById(id, Document.class, COLLECTION)).map(this::listed);
    }

    private List<StepExecution> list(Criteria criteria) {
        return mongo.find(Query.query(criteria), Document.class, COLLECTION).stream().map(this::listed).toList();
    }

    private List<StepExecution> find(Criteria criteria) {
        return mongo.find(Query.query(criteria), Document.class, COLLECTION).stream().map(this::read).toList();
    }

    @Override
    public List<StepExecution> findAll() {
        return mongo.findAll(Document.class, COLLECTION).stream().map(this::listed).toList();
    }

    @Override
    public void deleteAllById(List<String> ids) {
        identities.forget(ids);
        mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
    }

    @Override
    public void forget(java.util.Collection<String> ids) {
        identities.forget(ids);
    }

    @Override
    public List<StepExecution> findByProcessId(String processId) {
        return find(Criteria.where("processId").is(processId)).stream()
                .sorted(Comparator.comparingLong(StepExecution::getOrder)).toList();
    }

    @Override
    public Map<String, List<StepExecution>> findByProcessIds(Collection<String> processIds) {
        var result = new LinkedHashMap<String, List<StepExecution>>();
        if (processIds == null || processIds.isEmpty()) {
            return result;
        }
        list(Criteria.where("processId").in(processIds)).stream()
                .sorted(Comparator.comparingLong(StepExecution::getOrder))
                .forEach(se -> result.computeIfAbsent(se.getProcessId(), k -> new java.util.ArrayList<>()).add(se));
        return result;
    }

    @Override
    public List<StepExecution> findPendingOrRunning() {
        return list(Criteria.where("status").in(LIVE));
    }

    @Override
    public List<StepExecution> findPendingOrRunningByProcessId(String processId) {
        return find(Criteria.where("processId").is(processId).and("status").in(LIVE));
    }

    @Override
    public List<StepExecution> findDue(LocalDateTime now) {
        // PENDING/RUNNING (timeouts, timers) plus AWAITING_RETRY (backoffs), as the JPA scan.
        var statuses = new java.util.ArrayList<>(LIVE);
        statuses.add(StepExecutionStatus.AWAITING_RETRY.name());
        return list(Criteria.where("status").in(statuses).and("deadlineAt").lte(MongoDocuments.bson(now)));
    }

    /** The JPA query's semantics; see {@code StepExecutionEntityRepository#countStalled}. */
    @Override
    public long countStalled(LocalDateTime startedBefore) {
        var counted = mongo.count(Query.query(Criteria.where("status").in(LIVE).and("deadlineAt").is(null)
                .and(AWAITS_WORKER).is(true).and("startedAt").lt(MongoDocuments.bson(startedBefore))), COLLECTION);
        // Written before the field existed: judged one by one, until they are saved again or finish.
        var unmarked = list(Criteria.where("status").in(LIVE).and("deadlineAt").is(null).and(AWAITS_WORKER).exists(false))
                .stream().filter(MongoStepExecutionRepository::awaitsWorker)
                .filter(se -> se.getStartedAt() != null && se.getStartedAt().isBefore(startedBefore)).count();
        return counted + unmarked;
    }

    private static boolean hasNoDeadline(StepExecution se) {
        return se.getDeadlineAt() == null && se.getStatus() != null && LIVE.contains(se.getStatus().name());
    }

    /** A forEach container owes nothing itself: its iterations, which are counted, are the work. */
    private static boolean awaitsWorker(StepExecution se) {
        var type = se.stepTypeName();
        return (type == null || AWAITING_A_WORKER.contains(type))
                && !(se.getParentExecutionId() == null && se.getScopeJson() != null);
    }

    @Override
    public List<StepExecution> findDueByProcessId(String processId, LocalDateTime now) {
        return find(Criteria.where("processId").is(processId).and("status").in(LIVE)
                .and("deadlineAt").lte(MongoDocuments.bson(now)));
    }

    @Override
    public List<StepExecution> findDueRetriesByProcessId(String processId, LocalDateTime now) {
        return find(Criteria.where("processId").is(processId).and("status").is(StepExecutionStatus.AWAITING_RETRY.name())
                .and("deadlineAt").lte(MongoDocuments.bson(now)));
    }

    @Override
    public List<StepExecution> findWaitingForMessage(String messageName, String correlationKey) {
        if (messageName == null || correlationKey == null) {
            return List.of(); // a null stored or asked key matches nothing, as SQL equality
        }
        return list(Criteria.where("status").is(StepExecutionStatus.PENDING.name())
                .and("awaitingMessageName").is(messageName).and("awaitingCorrelationKey").is(correlationKey));
    }
}
