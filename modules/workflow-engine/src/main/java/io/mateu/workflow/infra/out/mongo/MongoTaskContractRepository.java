package io.mateu.workflow.infra.out.mongo;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.infra.out.classpath.ClasspathTaskContractRepository;
import io.mateu.workflow.tasks.TaskContract;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

/**
 * Task contracts in Mongo mode: the classpath's, plus every version registered since (through the API or an
 * import), kept in {@code ec_task_contract} one document per {@code id@version} and put back at startup.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@Slf4j
public class MongoTaskContractRepository extends ClasspathTaskContractRepository {

    static final String COLLECTION = "ec_task_contract";
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    final MongoTemplate mongo;
    private boolean restoring;

    public MongoTaskContractRepository(MongoTemplate mongo) {
        super(); // the classpath's contracts, through save() while mongo is still null: not written back
        this.mongo = mongo;
    }

    @PostConstruct
    void restoreKept() {
        restoring = true;
        try {
            for (var document : mongo.findAll(Document.class, COLLECTION)) {
                known.put(document.getString("_id"), stampOf(document));
                try {
                    super.save(JSON.readValue(document.getString(MongoDocuments.JSON), TaskContract.class));
                } catch (Exception e) {
                    log.error("Could not read the kept task contract {}", document.get("_id"), e);
                }
            }
        } finally {
            restoring = false;
        }
    }

    private final java.util.Map<String, String> known = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong lookedAt = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());

    /** Takes the contracts other nodes registered since the last look; at most one look per second. */
    private void refresh() {
        var last = lookedAt.get();
        if (mongo == null || restoring || System.nanoTime() - last < MongoWorkflowDefinitionRepository.REFRESH_MS * 1_000_000
                || !lookedAt.compareAndSet(last, System.nanoTime())) {
            return;
        }
        try {
            var query = new org.springframework.data.mongodb.core.query.Query();
            query.fields().include(MongoWorkflowDefinitionRepository.STAMP);
            for (var kept : mongo.find(query, Document.class, COLLECTION)) {
                var ref = kept.getString("_id");
                var stamp = stampOf(kept);
                if (!stamp.equals(known.get(ref))) {
                    var document = mongo.findById(ref, Document.class, COLLECTION);
                    if (document != null) {
                        super.save(JSON.readValue(document.getString(MongoDocuments.JSON), TaskContract.class));
                        known.put(ref, stampOf(document));
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Could not look for task contracts other nodes registered; going on with the ones known", e);
        }
    }

    private static String stampOf(Document document) {
        var stamp = document.getString(MongoWorkflowDefinitionRepository.STAMP);
        return stamp == null ? "" : stamp;
    }

    @Override
    public java.util.Optional<TaskContract> find(String id, int version) {
        refresh();
        return super.find(id, version);
    }

    @Override
    public java.util.Optional<TaskContract> findLatest(String id) {
        refresh();
        return super.findLatest(id);
    }

    @Override
    public java.util.List<TaskContract> findAll() {
        refresh();
        return super.findAll();
    }

    @Override
    public String save(TaskContract contract) {
        var ref = super.save(contract);
        if (mongo != null && !restoring) {
            try {
                var stamp = java.util.UUID.randomUUID().toString();
                mongo.save(new Document("_id", ref).append(MongoDocuments.JSON, JSON.writeValueAsString(contract))
                        .append(MongoWorkflowDefinitionRepository.STAMP, stamp), COLLECTION);
                known.put(ref, stamp);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("Cannot keep task contract " + ref, e);
            }
        }
        return ref;
    }
}
