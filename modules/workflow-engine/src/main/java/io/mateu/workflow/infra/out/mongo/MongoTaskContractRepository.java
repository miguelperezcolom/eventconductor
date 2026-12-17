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

    @Override
    public String save(TaskContract contract) {
        var ref = super.save(contract);
        if (mongo != null && !restoring) {
            try {
                mongo.save(new Document("_id", ref).append(MongoDocuments.JSON, JSON.writeValueAsString(contract)), COLLECTION);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("Cannot keep task contract " + ref, e);
            }
        }
        return ref;
    }
}
