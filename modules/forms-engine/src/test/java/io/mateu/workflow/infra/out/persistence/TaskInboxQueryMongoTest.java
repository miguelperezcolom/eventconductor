package io.mateu.workflow.infra.out.persistence;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.infra.out.mongo.MongoFormExecutionRepository;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mongodb.MongoDBContainer;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The task inbox contract on MongoDB ({@code forms.persistence=mongo}): the same seed, the same queries, the
 * same answers as the memory store. A Testcontainers MongoDB, or {@code -Dworkflow.tests.mongo.uri}; skipped
 * without either.
 */
class TaskInboxQueryMongoTest extends TaskInboxQueryContract {

    private static MongoDBContainer container;
    private static MongoClient client;
    private MongoTemplate mongo;

    private static synchronized MongoClient client() {
        if (client == null) {
            var uri = System.getProperty("workflow.tests.mongo.uri", "");
            if (uri.isBlank()) {
                boolean docker;
                try {
                    docker = DockerClientFactory.instance().isDockerAvailable();
                } catch (Throwable e) {
                    docker = false;
                }
                assumeTrue(docker, "Docker is not available: MongoDB tests are skipped");
                container = new MongoDBContainer("mongo:8.0");
                container.start();
                uri = container.getConnectionString();
            }
            client = MongoClients.create(uri);
        }
        return client;
    }

    @Override
    FormExecutionRepository openStore() {
        mongo = new MongoTemplate(client(), "forms_" + System.nanoTime());
        return new MongoFormExecutionRepository(mongo);
    }

    @Override
    void insertLegacyTask() {
        // As a store from before assignment wrote it: none of the later fields in the document.
        mongo.insert(new Document("_id", "t-legacy").append("status", "PENDING").append("formId", "approve")
                .append("processId", "p-9").append("stepExecutionId", "se-t-legacy")
                .append("json", "{\"id\":\"t-legacy\",\"formId\":\"approve\",\"processId\":\"p-9\","
                        + "\"stepId\":\"s1\",\"stepExecutionId\":\"se-t-legacy\",\"variables\":[],\"values\":[],"
                        + "\"status\":\"PENDING\"}"), "ec_form_execution");
    }

    @Override
    DataSource newDatabase() {
        return null;
    }

    @Override
    void dispose(DataSource dataSource) {
        if (mongo != null) {
            mongo.getDb().drop();
        }
    }
}
