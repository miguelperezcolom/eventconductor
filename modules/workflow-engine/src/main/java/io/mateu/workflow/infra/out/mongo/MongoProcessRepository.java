package io.mateu.workflow.infra.out.mongo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Processes in MongoDB ({@code ec_process}), with the memory store's semantics and its sealing of sensitive
 * variables from JPA: a process's variables and its reply are written sealed by its definition's policy and
 * opened on the way back. The business key a run holds is unique through a partial unique index on
 * {@code heldKey}, the database's UNIQUE column in JPA mode.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoProcessRepository implements ProcessRepository {

    static final String COLLECTION = "ec_process";

    final MongoTemplate mongo;
    final MongoIdentityMap<Process> identities = new MongoIdentityMap<>(Process::storeStamp, Process::getStoreStamp);
    private final java.util.concurrent.atomic.AtomicInteger saves = new java.util.concurrent.atomic.AtomicInteger();
    final MongoOutbox outbox;

    @Autowired
    io.mateu.workflow.application.services.ProcessStatusAnnouncer processStatusAnnouncer;

    @Autowired
    ObjectProvider<io.mateu.workflow.application.sync.EngineReplyPolicy> engineReplyPolicy;

    @Autowired
    ObjectProvider<io.mateu.workflow.application.out.ReplySignal> replySignal;

    @Autowired
    ObjectProvider<StepExecutionRepository> stepExecutionRepository;

    @Autowired(required = false)
    io.mateu.workflow.application.services.SearchAttributeIndexer searchAttributeIndexer;

    VariableProtection protection = VariableProtection.none();

    public MongoProcessRepository(MongoTemplate mongo, MongoOutbox outbox) {
        this.mongo = mongo;
        this.outbox = outbox;
    }

    @Autowired(required = false)
    void protection(VariableProtection protection) {
        this.protection = protection;
    }

    @Override
    public Optional<Process> findById(String id) {
        return Optional.ofNullable(mongo.findById(id, Document.class, COLLECTION)).map(this::read);
    }

    @Override
    public String save(Process process) {
        engineReplyPolicy.ifAvailable(policy -> policy.apply(process));
        if (processStatusAnnouncer.isEnabled()) {
            var previous = Optional.ofNullable(mongo.findById(process.id(), Document.class, COLLECTION))
                    .map(d -> ProcessStatus.valueOf(d.getString("status"))).orElse(null);
            processStatusAnnouncer.announceIfChanged(process, previous,
                    searchAttributeIndexer == null ? null : searchAttributeIndexer.index(process));
        }
        var events = process.popEvents();
        var sensitive = protection.policies().of(process);
        var document = write(process, sensitive);
        var staged = outbox.stage(events, sensitive);
        var over = identities.over(process.id(), process);
        var before = identities.saving(process.id(), process, document);
        try {
            outbox.write(COLLECTION, document, staged, over);
        } catch (RuntimeException e) {
            // Not written, or not known to be: the instance in hand may carry changes the database does not have,
            // and must not be handed out as if it were stored. The next read takes what the database holds.
            identities.notSaved(process.id(), process, before);
            throw e;
        }
        if (saves.incrementAndGet() % 1000 == 0) {
            identities.sweep();
        }
        if (process.hasReplied()) {
            replySignal.ifAvailable(signal -> signal.replyRecorded(process.id()));
        }
        outbox.release(COLLECTION, process.id(), staged, events);
        return process.id();
    }

    @Override
    public String saveUnfinished(Process process, boolean cancel) {
        var operationId = java.util.UUID.randomUUID().toString();
        process.send(new io.mateu.workflow.dtos.events.domain.OperationLeftUnfinished(operationId, process.id(), cancel));
        save(process);
        return operationId;
    }

    @Override
    public void operationFinished(String processId, String operationId) {
        if (operationId != null) {
            outbox.unstage(COLLECTION, processId, List.of(new Document("_id", operationId)));
        }
    }

    private Document write(Process process, io.mateu.workflow.crypto.SensitiveNames sensitive) {
        ObjectNode node = MongoDocuments.tree(process);
        node.remove("variables");
        var reply = node.get("reply");
        if (reply instanceof ObjectNode replyNode && replyNode.hasNonNull("payload")) {
            replyNode.put("payload", protection.sealBlob(replyNode.get("payload").asText(), sensitive));
        }
        var key = process.getBusinessKey() == null || process.getBusinessKey().isBlank() ? null : process.getBusinessKey();
        var document = new Document("_id", process.id());
        document.put(MongoDocuments.JSON, node.toString());
        document.put("variables", protection.variablesJson(process.getVariables(), sensitive));
        document.put("businessKey", key);
        // Only the run holding its key carries it here: the partial unique index makes a second holder fail.
        if (key != null && !process.isBusinessKeyReleased()) {
            document.put("heldKey", key);
        }
        document.put("status", process.getStatus() == null ? null : process.getStatus().name());
        document.put("workflowDefinitionId", process.getWorkflowDefinitionId());
        document.put("parentStepExecutionId", process.getParentStepExecutionId());
        document.put("created", MongoDocuments.bson(process.getCreated()));
        document.put("finished", MongoDocuments.bson(process.getFinished()));
        return document;
    }

    Process read(Document document) {
        return identities.read(document, this::decode);
    }

    /**
     * For the queries over several processes: one whose values cannot be opened is listed with them still sealed
     * (a view shows them masked) instead of failing the whole query. Whoever acts on it reads it by its id.
     */
    private Process listed(Document document) {
        try {
            return read(document);
        } catch (io.mateu.workflow.crypto.VariableDecryptionException e) {
            return decode(document, protection.toShow()); // and not kept as the instance of its document
        }
    }

    private Process decode(Document document) {
        return decode(document, protection);
    }

    private Process decode(Document document, VariableProtection protection) {
        ObjectNode node = MongoDocuments.tree(document.getString(MongoDocuments.JSON));
        var reply = node.get("reply");
        if (reply instanceof ObjectNode replyNode && replyNode.hasNonNull("payload")) {
            replyNode.put("payload", protection.openBlob(replyNode.get("payload").asText()));
        }
        node.set("variables", MongoDocuments.node(protection.variablesFromJson(document.getString("variables"))));
        var process = MongoDocuments.treeToValue(node, Process.class);
        // Registered, so its step executions and events find the process's policy without loading it again.
        protection.policies().of(process);
        return process;
    }

    /** A process looked at and not acted on: found even when its values cannot be opened. */
    Optional<Process> look(String id) {
        return Optional.ofNullable(mongo.findById(id, Document.class, COLLECTION)).map(this::listed);
    }

    @Override
    public List<Process> findAll() {
        return mongo.findAll(Document.class, COLLECTION).stream().map(this::listed).toList();
    }

    @Override
    public void deleteAllById(List<String> ids) {
        identities.forget(ids);
        mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
    }

    @Override
    public Optional<Process> findByBusinessKey(String businessKey) {
        if (businessKey == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(mongo.findOne(Query.query(Criteria.where("heldKey").is(businessKey)),
                Document.class, COLLECTION)).map(this::read);
    }

    @Override
    public List<Process> findAllByBusinessKey(String businessKey) {
        if (businessKey == null) {
            return List.of();
        }
        return mongo.find(Query.query(Criteria.where("businessKey").is(businessKey)).with(Sort.by("created")),
                Document.class, COLLECTION).stream().map(this::listed)
                .sorted(Comparator.comparing(Process::getCreated, Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
    }

    @Override
    public Map<String, String> findChildIdsByParentStepExecutionIds(Collection<String> parentStepExecutionIds) {
        var result = new HashMap<String, String>();
        if (parentStepExecutionIds == null || parentStepExecutionIds.isEmpty()) {
            return result;
        }
        mongo.find(Query.query(Criteria.where("parentStepExecutionId").in(parentStepExecutionIds))
                                .with(Sort.by("created", "_id")), Document.class, COLLECTION)
                .forEach(d -> result.put(d.getString("parentStepExecutionId"), d.getString("_id")));
        return result;
    }

    @Override
    public List<String> findTestRunDefinitionIds(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        var query = Query.query(Criteria.where("workflowDefinitionId")
                .regex("^" + java.util.regex.Pattern.quote(io.mateu.workflow.domain.aggregates.TestRunIds.PREFIX)))
                .with(Sort.by(Sort.Direction.DESC, "created")).limit(limit);
        query.fields().include("workflowDefinitionId");
        return mongo.find(query, Document.class, COLLECTION).stream()
                .map(d -> d.getString("workflowDefinitionId")).toList();
    }

    @Override
    public long countByStatus(ProcessStatus status) {
        return mongo.count(Query.query(Criteria.where("status").is(status.name())), COLLECTION);
    }

    private static final List<String> IN_FLIGHT = java.util.Arrays.stream(io.mateu.workflow.domain.aggregates.StepExecutionStatus.values())
            .filter(io.mateu.workflow.domain.aggregates.StepExecutionStatus::keepsTheProcessInFlight).map(Enum::name).toList();

    /** The JPA query's semantics; see {@code ProcessEntityRepository#findStalled}. */
    @Override
    public List<String> findStalled(LocalDateTime idleBefore, int limit) {
        var steps = stepExecutionRepository.getIfAvailable();
        if (steps == null) {
            return List.of();
        }
        record Candidate(String id, LocalDateTime lastMoved) {
        }
        var running = Query.query(Criteria.where("status").is(ProcessStatus.RUNNING.name()));
        running.fields().include("_id");
        var ids = mongo.find(running, Document.class, COLLECTION).stream().map(d -> d.getString("_id")).toList();
        var candidates = new java.util.ArrayList<String>();
        // The healthy ones, nearly all, are ruled out by the index a batch at a time; only the rest are read.
        for (int from = 0; from < ids.size(); from += 500) {
            var batch = ids.subList(from, Math.min(ids.size(), from + 500));
            var inFlight = new java.util.HashSet<>(mongo.findDistinct(Query.query(Criteria.where("processId").in(batch)
                            .and("status").in(IN_FLIGHT)), "processId", MongoStepExecutionRepository.COLLECTION, String.class));
            batch.stream().filter(id -> !inFlight.contains(id)).forEach(candidates::add);
        }
        return candidates.stream()
                .map(id -> {
                    var executions = steps.findByProcessIds(List.of(id)).getOrDefault(id, List.of());
                    if (executions.stream().anyMatch(se -> se.getStatus().keepsTheProcessInFlight())) {
                        return null; // it moved on since the batch was read
                    }
                    var lastMoved = executions.stream().map(StepExecution::getFinishedAt).filter(Objects::nonNull)
                            .max(Comparator.naturalOrder()).orElse(null);
                    return lastMoved != null && lastMoved.isBefore(idleBefore) ? new Candidate(id, lastMoved) : null;
                })
                .filter(Objects::nonNull)
                .sorted(Comparator.comparing(Candidate::lastMoved).reversed())
                .limit(limit)
                .map(Candidate::id)
                .toList();
    }
}
