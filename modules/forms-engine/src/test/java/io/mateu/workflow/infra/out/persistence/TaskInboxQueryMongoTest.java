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
import java.util.List;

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
    void inATransaction(Runnable work) {
        work.run();
    }

    @Override
    void inAPersistenceContext(Runnable work) {
        work.run();
    }

    /** With a key, neither the variables nor the answers are in the document; without it, the inbox still lists. */
    @org.junit.jupiter.api.Test
    void whatATaskCarriesIsStoredSealedAndReadInClear() {
        var keys = new io.mateu.workflow.crypto.VariableEncryption(new io.mateu.workflow.crypto.AesGcmVariableCodec(
                "k1", java.util.Map.of("k1", new byte[32])));
        var store = new MongoFormExecutionRepository(mongo);
        store.save(task("t-before"));
        keys(store, keys);
        store.save(task("t-sealed").withVariables(List.of(new io.mateu.workflow.domain.Variable("card", keys.seal("4111111111111111")))));

        var raw = mongo.findById("t-sealed", Document.class, "ec_form_execution").toJson();
        org.assertj.core.api.Assertions.assertThat(raw).doesNotContain("4111111111111111", "my own words").contains("ec:enc:v1:k1:");
        for (var id : List.of("t-sealed", "t-before")) {
            var read = store.findById(id).orElseThrow();
            org.assertj.core.api.Assertions.assertThat(read.variables().getFirst().value()).isEqualTo("4111111111111111");
            org.assertj.core.api.Assertions.assertThat(read.values().getFirst().value()).isEqualTo("my own words");
        }
        // Changed, it is sealed again and still whole.
        store.update("t-sealed", task -> task.withPriority(9));
        org.assertj.core.api.Assertions.assertThat(store.findById("t-sealed").orElseThrow().values().getFirst().value()).isEqualTo("my own words");

        keys(store, io.mateu.workflow.crypto.VariableEncryption.DISABLED);
        org.assertj.core.api.Assertions.assertThat(store.findAll()).extracting(io.mateu.workflow.domain.FormExecution::id)
                .contains("t-sealed", "t-before", "t-open");
        // A node without the key hands on what it cannot read, and does not spoil it.
        store.update("t-sealed", task -> task.withPriority(10));
        keys(store, keys);
        org.assertj.core.api.Assertions.assertThat(store.findById("t-sealed").orElseThrow().values().getFirst().value()).isEqualTo("my own words");
    }

    private static void keys(MongoFormExecutionRepository store, io.mateu.workflow.crypto.VariableEncryption keys) {
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(store, "encryption", new Object[] {keys});
    }

    private static io.mateu.workflow.domain.FormExecution task(String id) {
        return io.mateu.workflow.domain.FormExecution.builder().id(id).formId("approve")
                .status(io.mateu.workflow.domain.FormExecutionStatus.ASSIGNED)
                .variables(List.of(new io.mateu.workflow.domain.Variable("card", "4111111111111111")))
                .values(List.of(new io.mateu.workflow.domain.Value("note", "my own words"))).build();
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

    /** The SQL variant checks a column's width; here, that a form keeps a 2,000-character label through MongoDB. */
    @Override
    @org.junit.jupiter.api.Test
    void aLongFieldLabelIsStoredWhole() {
        var label = "Do you accept the conditions described above, in full? ".repeat(40).substring(0, 2000);
        var field = io.mateu.core.infra.JsonSerializer.pojoFromJson(
                "{\"id\": \"accept\", \"dataType\": \"string\", \"label\": \"" + label + "\"}", io.mateu.workflow.domain.Field.class);
        var forms = new io.mateu.workflow.infra.out.mongo.MongoFormRepository(mongo);
        forms.save(new io.mateu.workflow.domain.Form("long-label-form", "Long label", null, java.util.List.of(field)));
        org.assertj.core.api.Assertions.assertThat(forms.findById("long-label-form").orElseThrow().fields().get(0).label())
                .isEqualTo(label);
    }

    /**
     * Writers in one engine take turns on a task instead of racing for it. Each of them reads, decides and
     * writes conditionally on what it read; racing, the writer that just won reads the new state first and
     * tends to win again, so one that keeps losing used to run out of attempts and fail with "kept changing"
     * (or, in a claim, report the task taken). Eight writers, each holding its read a moment before writing.
     */
    @org.junit.jupiter.api.Test
    void eightWritersHoldingTheirReadAllLandWithoutRunningOutOfAttempts() throws Exception {
        assertEveryUpdateLands(java.util.Collections.nCopies(8, db), 30);
    }

    /** Two engines on one database do not share their turns: there the conditional write and the pause settle it. */
    @org.junit.jupiter.api.Test
    void writersInTwoEnginesAllLandToo() throws Exception {
        var other = new MongoFormExecutionRepository(mongo);
        assertEveryUpdateLands(List.of(db, other, db, other, db, other, db, other), 25);
    }

    private void assertEveryUpdateLands(List<FormExecutionRepository> writers, int rounds) throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(writers.size());
        try {
            var done = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (var store : writers) {
                done.add(pool.submit(() -> {
                    for (int i = 0; i < rounds; i++) {
                        store.update("t-cand-group", task -> {
                            try {
                                Thread.sleep(1); // holds what it read a moment before writing
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            return task.withEscalationLevel(task.escalations() + 1);
                        });
                    }
                    return null;
                }));
            }
            for (var writer : done) {
                writer.get(120, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        org.assertj.core.api.Assertions.assertThat(db.findById("t-cand-group").orElseThrow().escalations())
                .isEqualTo(writers.size() * rounds);
    }
}
