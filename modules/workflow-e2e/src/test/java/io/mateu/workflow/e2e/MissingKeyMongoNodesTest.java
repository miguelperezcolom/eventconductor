package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.e2e.support.MissingKeyScenario;
import io.mateu.workflow.e2e.support.MongoNodes;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link MissingKeyScenario} on MongoDB, whose relay delivers what a node left undelivered. */
class MissingKeyMongoNodesTest extends MissingKeyScenario {

    private final String database = MongoNodes.freshDatabase();
    private int nodes;

    @Override
    protected ConfigurableApplicationContext up(String... properties) {
        var all = new java.util.ArrayList<>(java.util.List.of("--workflow.mongo.outbox.inline-grace-ms=1000",
                "--workflow.mongo.outbox.claim-lease-ms=1000"));
        all.addAll(java.util.List.of(properties));
        return MongoNodes.node("n" + nodes++, database, null, all.toArray(String[]::new));
    }

    /** As a node that died right after creating it: its first event stored, and nobody's. */
    @Override
    protected void leaveItsFirstEventPending(String key) {
        started(key);
        var process = node().getBean(ProcessRepository.class).findByBusinessKey(key).orElseThrow();
        var event = new io.mateu.workflow.dtos.events.domain.ProcessCreated(process.id(), process.getVariables().stream()
                .map(v -> new io.mateu.workflow.dtos.Variable(v.name(), v.value())).toList());
        var sealed = node().getBean(io.mateu.workflow.application.services.VariableProtection.class).sealPayload(
                io.mateu.core.infra.JsonSerializer.toJson(event), io.mateu.workflow.application.services
                        .SensitiveVariableMasking.namesOf(process));
        MongoNodes.database(database).getCollection("ec_outbox").insertOne(new Document("_id", "left-by-a-dead-node")
                .append("type", event.getClass().getName()).append("payload", sealed).append("status", "Pending")
                .append("createdAt", new java.util.Date(0)).append("claimUntil", new java.util.Date(0)));
    }

    @Override
    protected long eventsSetAsideAsDefective() {
        return MongoNodes.database(database).getCollection("ec_outbox").countDocuments(new Document("status", "Error"));
    }

    @AfterEach
    void drop() {
        MongoNodes.database(database).drop();
    }
}
