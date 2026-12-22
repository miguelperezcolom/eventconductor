package io.mateu.workflow.infra.out.mongo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mongodb.MongoDBContainer;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * One MongoDB for the test JVM and a fresh database per caller: a Testcontainers container, or the server
 * {@code -Dworkflow.tests.mongo.uri} names. Without either (no Docker) the caller is skipped, never failed —
 * as the PostgreSQL tests.
 */
final class MongoTestDatabase {

    private static final AtomicInteger DATABASES = new AtomicInteger();
    private static MongoDBContainer container;
    private static MongoClient client;

    private MongoTestDatabase() {
    }

    static synchronized MongoTemplate fresh() {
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
        var template = new MongoTemplate(client, "t" + System.nanoTime() + "_" + DATABASES.incrementAndGet());
        MongoPersistenceConfiguration.createIndexes(template);
        return template;
    }
}
