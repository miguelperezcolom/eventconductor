package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.domain.Form;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Form definitions on MongoDB (forms.persistence=mongo). Skipped without Docker (or -Dworkflow.tests.mongo.uri). */
class MongoFormRepositoryTest {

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
    void aFormIsKeptReadAndDeleted() {
        var forms = new MongoFormRepository(freshDatabase());
        var form = new Form("f1", "Approve", "Approve a refund", List.of(new io.mateu.workflow.domain.Field("decision",
                "Decision", io.mateu.uidl.data.FieldDataType.string, io.mateu.uidl.data.FieldStereotype.regular, false, null)));
        forms.save(form);
        assertThat(forms.findById("f1")).contains(form);
        assertThat(forms.findAll()).containsExactly(form);
        forms.deleteAllById(List.of("f1"));
        assertThat(forms.findById("f1")).isEmpty();
    }
}
