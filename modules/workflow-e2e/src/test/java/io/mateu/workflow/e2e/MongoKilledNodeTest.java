package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.MongoNodes;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** "Events survive a crash": a node killed while an in-process worker runs, and another node on the same database. */
class MongoKilledNodeTest {

    private void survives(String dieIn) throws Exception {
        var database = MongoNodes.freshDatabase();
        MongoNodes.nodeKilledIn(database, "sequential-3", "killed", dieIn);
        try (var other = MongoNodes.node("other", database, null, "--workflow.mongo.outbox.inline-grace-ms=1000")) {
            // The dead node claimed its rows with the default 60 s; its lease on the process, with 300 s. Waited out here.
            MongoNodes.database(database).getCollection("ec_outbox").updateMany(new org.bson.Document(),
                    new org.bson.Document("$set", new org.bson.Document("claimUntil", new java.util.Date(0))));
            MongoNodes.database(database).getCollection("ec_process_lock").deleteMany(new org.bson.Document());
            try {
                await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                        assertThat(MongoNodes.process(other, "killed").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
            } catch (org.awaitility.core.ConditionTimeoutException stuck) {
                throw new AssertionError("20 s later: step " + dieIn + " is "
                        + MongoNodes.step(other, "killed", dieIn).getStatus() + ", its worker ran "
                        + MongoNodes.worker(other).invocationsOf(dieIn) + " times, outbox rows left: "
                        + MongoNodes.database(database).getCollection("ec_outbox").countDocuments(), stuck);
            }
        }
    }

    @Test
    void controlTheTaskOfTheFirstStepIsDeliveredAgain() throws Exception {
        survives("s1");
    }

    @Test
    void theTaskOfTheSecondStepIsDeliveredAgain() throws Exception {
        survives("s2");
    }
}
