package io.mateu.workflow.infra.out.mongo;

import java.util.concurrent.locks.ReentrantLock;
import java.util.Optional;
import java.util.Map;
import java.util.HashMap;
import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.infra.out.classpath.ClasspathWorkflowDefinitionRepository;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Workflow definitions in Mongo mode: the classpath's, read at every start as in memory mode, plus every
 * definition saved since — deployed through the API or the editor, imported from git or a directory — kept in
 * {@code ec_workflow_definition} and put back at startup. A kept definition replaces the classpath's copy of
 * the same id only when it is a later version; a definition deleted through the engine is gone from the
 * collection (one that is also a classpath file comes back with the file, as in memory mode).
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@Slf4j
public class MongoWorkflowDefinitionRepository extends ClasspathWorkflowDefinitionRepository {

    static final String COLLECTION = "ec_workflow_definition";

    final MongoTemplate mongo;

    public MongoWorkflowDefinitionRepository(io.mateu.workflow.application.services.TaskReferenceResolver taskReferenceResolver,
                                             io.mateu.workflow.crypto.VariableEncryption encryption,
                                             ObjectProvider<io.mateu.workflow.application.out.WorkflowAgentCatalogue> agentCatalogue,
                                             MongoTemplate mongo) {
        super(taskReferenceResolver, encryption, agentCatalogue);
        this.mongo = mongo;
    }

    /** Which save a document is of. */
    static final String STAMP = "stamp";
    /** How long a definition another node changed may go unnoticed here. */
    static final long REFRESH_MS = 1_000;

    private final Map<String, String> known = new HashMap<>();
    private final ReentrantLock storing = new ReentrantLock();
    private volatile long lookedAt = System.nanoTime();

    /** Takes what other nodes deployed, changed or deleted since the last look; at most one look per second. */
    private void refresh() {
        if (System.nanoTime() - lookedAt < REFRESH_MS * 1_000_000 || !storing.tryLock()) {
            return;
        }
        try {
            lookedAt = System.nanoTime();
            var query = new Query();
            query.fields().include(STAMP);
            var kept = new HashMap<String, String>();
            mongo.find(query, Document.class, COLLECTION).forEach(d -> kept.put(d.getString("_id"), stampOf(d)));
            for (var id : List.copyOf(known.keySet())) {
                if (!kept.containsKey(id)) {
                    takeOver(id, null);
                    known.remove(id);
                }
            }
            for (var id : kept.keySet()) {
                if (!kept.get(id).equals(known.get(id))) {
                    var document = mongo.findById(id, Document.class, COLLECTION);
                    if (document != null) {
                        known.put(id, stampOf(document));
                        takeOver(id, fromDocument(document));
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("Could not look for definitions other nodes changed; going on with the ones known", e);
        } finally {
            storing.unlock();
        }
    }

    private static String stampOf(Document document) {
        var stamp = document.getString(STAMP);
        return stamp == null ? "" : stamp;
    }

    @Override
    public Optional<WorkflowDefinition> findById(String id) {
        refresh();
        return super.findById(id);
    }

    @Override
    public List<WorkflowDefinition> findAll() {
        refresh();
        return super.findAll();
    }

    @PostConstruct
    void restoreKept() {
        for (var document : mongo.findAll(Document.class, COLLECTION)) {
            known.put(document.getString("_id"), stampOf(document));
            try {
                restore(fromDocument(document));
            } catch (Exception e) {
                log.error("Could not read the kept workflow definition {}", document.get("_id"), e);
            }
        }
    }

    @Override
    public String save(WorkflowDefinition def) {
        storing.lock();
        try {
            var id = super.save(def);
            // What the store holds — validated, its steps stamped — is what is kept, not what was handed in.
            var document = toDocument(super.findById(id).orElse(def));
            mongo.save(document, COLLECTION);
            known.put(id, stampOf(document));
            return id;
        } finally {
            storing.unlock();
        }
    }

    static final String RUNTIME_STATUS = "runtimeStatus";

    /**
     * The definition as its document. The runtime status — what an operator decided: disabled, archived — is
     * engine state the definition's JSON leaves out on purpose (it has no business in a definition file), so
     * it is kept beside it; without it a disabled or archived definition came back active after a restart.
     */
    static Document toDocument(WorkflowDefinition def) {
        return new Document("_id", def.id()).append(MongoDocuments.JSON, JsonSerializer.toJson(def))
                .append("version", def.version())
                .append(RUNTIME_STATUS, def.runtimeStatus().name())
                .append(STAMP, java.util.UUID.randomUUID().toString());
    }

    /** The definition a document holds; one written before the runtime status was kept reads as active. */
    static WorkflowDefinition fromDocument(Document document) {
        var def = JsonSerializer.pojoFromJson(document.getString(MongoDocuments.JSON), WorkflowDefinition.class);
        return def.withRuntimeStatus(io.mateu.workflow.domain.aggregates.WorkflowStatus.of(
                document.getString(RUNTIME_STATUS), false, false));
    }

    @Override
    public void deleteAllById(List<String> ids) {
        storing.lock();
        try {
            mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
            super.deleteAllById(ids);
            ids.forEach(known::remove);
        } finally {
            storing.unlock();
        }
    }
}
