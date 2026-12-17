package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.domain.Rule;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Rules on MongoDB (rules.persistence=mongo). Skipped without Docker (or -Dworkflow.tests.mongo.uri). */
class MongoRuleRepositoryTest {

    private static org.testcontainers.mongodb.MongoDBContainer container;
    private static com.mongodb.client.MongoClient client;

    static synchronized org.springframework.data.mongodb.core.MongoTemplate freshDatabase() {
        if (client == null) {
            var uri = System.getProperty("workflow.tests.mongo.uri", "");
            if (uri.isBlank()) {
                boolean docker;
                try {
                    docker = org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
                } catch (Throwable e) {
                    docker = false;
                }
                org.junit.jupiter.api.Assumptions.assumeTrue(docker, "Docker is not available: MongoDB tests are skipped");
                container = new org.testcontainers.mongodb.MongoDBContainer("mongo:8.0");
                container.start();
                uri = container.getConnectionString();
            }
            client = com.mongodb.client.MongoClients.create(uri);
        }
        return new org.springframework.data.mongodb.core.MongoTemplate(client, "t_" + System.nanoTime());
    }

    @Test
    void aRuleIsKeptReadAndDeleted() {
        var rules = new MongoRuleRepository(freshDatabase());
        var rule = new Rule("r1", "Discount", "10% off", null, 2, 5, List.of("pricing"), "amount > 100", List.of(),
                null, null, null, null);
        rules.save(rule);
        assertThat(rules.findById("r1")).contains(rule);
        assertThat(rules.findAll()).containsExactly(rule);
        rules.deleteAllById(List.of("r1"));
        assertThat(rules.findById("r1")).isEmpty();
    }
}
