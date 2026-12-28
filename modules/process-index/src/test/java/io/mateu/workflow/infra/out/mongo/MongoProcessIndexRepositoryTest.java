package io.mateu.workflow.infra.out.mongo;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.mateu.workflow.application.readmodel.ProcessIndexRow;
import io.mateu.workflow.search.SearchAttributeType;
import io.mateu.workflow.search.SearchAttributeValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.mongodb.MongoDBContainer;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The process index on MongoDB keeps the memory store's rules. Skipped without Docker (or -Dworkflow.tests.mongo.uri). */
class MongoProcessIndexRepositoryTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 17, 10, 0);
    private static MongoDBContainer container;
    private static MongoClient client;

    MongoProcessIndexRepository index;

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

    @BeforeEach
    void fresh() {
        index = new MongoProcessIndexRepository(new MongoTemplate(client(), "index_" + System.nanoTime()));
    }

    private static ProcessIndexRow row(String id, String status, LocalDateTime updatedAt) {
        return new ProcessIndexRow(id, "bk-" + id, "Order", "wf", 2, status, 40, T0, T0, null, updatedAt, "s1",
                List.of(new SearchAttributeValue("amount", SearchAttributeType.NUMBER, null, 12.5, null),
                        new SearchAttributeValue("due", SearchAttributeType.DATE, null, null, T0)));
    }

    @Test
    void theLastWriteWinsAndALateOlderRowDoesNot() {
        index.upsert(row("p1", "RUNNING", T0));
        index.upsert(row("p1", "COMPLETED", T0.plusMinutes(1)));
        index.upsert(row("p1", "RUNNING", T0.plusSeconds(30)));
        var stored = index.findByProcessId("p1").orElseThrow();
        assertThat(stored.status()).isEqualTo("COMPLETED");
        assertThat(stored).isEqualTo(row("p1", "COMPLETED", T0.plusMinutes(1)));
    }

    @Test
    void rowsAreFoundByStatusDefinitionAndBusinessKeyAndCounted() {
        index.upsert(row("p1", "RUNNING", T0));
        index.upsert(row("p2", "ERROR", T0));
        index.upsert(new ProcessIndexRow("p3", null, "Other", "wf2", 1, "RUNNING", 0, null, null, null, null, null, null));
        assertThat(index.findByStatusIn(List.of("RUNNING"))).extracting(ProcessIndexRow::processId)
                .containsExactlyInAnyOrder("p1", "p3");
        assertThat(index.findByWorkflowDefinitionIdAndStatusIn("wf", List.of("RUNNING", "ERROR")))
                .extracting(ProcessIndexRow::processId).containsExactlyInAnyOrder("p1", "p2");
        assertThat(index.findByBusinessKey("bk-p2")).map(ProcessIndexRow::processId).contains("p2");
        assertThat(index.countByStatus()).containsEntry("RUNNING", 2L).containsEntry("ERROR", 1L);
        assertThat(index.findByProcessId("p3").orElseThrow().searchAttributes()).isNull();
        assertThat(index.deleteByProcessIds(List.of("p1", "p9"))).isEqualTo(1);
        assertThat(index.findByProcessId("p1")).isEmpty();
    }

    /** A key that may be used again has several processes, and all of them count. */
    @Test
    void everyProcessThatHadAKeyIsFound() {
        index.upsert(new ProcessIndexRow("r1", "again", "Other", "wf", 1, "RUNNING", 0, null, null, null, null, null, null));
        index.upsert(new ProcessIndexRow("r2", "again", "Other", "wf", 1, "RUNNING", 0, null, null, null, null, null, null));
        index.upsert(new ProcessIndexRow("r3", "other", "Other", "wf", 1, "RUNNING", 0, null, null, null, null, null, null));
        assertThat(index.findAllByBusinessKey("again")).extracting(ProcessIndexRow::processId)
                .containsExactlyInAnyOrder("r1", "r2");
        assertThat(index.findAllByBusinessKey("never")).isEmpty();
    }
}
