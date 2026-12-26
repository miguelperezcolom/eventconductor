package io.mateu.workflowdist;

import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.ChildPod;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.SyncCalls;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two pods, one two seconds behind the other, and the process index on. Promise (process-index.md): the index keeps the
 * latest state; it is behind by the lag of the projection, not for good.
 */
class ProcessIndexWithClocksApartTest extends AbstractDistTest {

    static final Map<String, Object> INDEX = Map.of("workflow.projection.enabled", "true", "workflow.sync.max-deadline-ms", "60000");

    @BeforeAll
    static void infra() {
        DistInfra.ensureWorkerStarted();
    }

    @Test
    void a_control_sameClock() throws Exception {
        assertThat(wrongInTheIndex(0)).isEmpty();
    }

    @Test
    void b_onePodTwoSecondsBehind() throws Exception {
        assertThat(wrongInTheIndex(-2000)).isEmpty();
    }

    private List<Map<String, Object>> wrongInTheIndex(long offset) throws Exception {
        var run = "dist-idx-" + UUID.randomUUID().toString().substring(0, 8) + "-";
        try (var other = ChildPod.start(INDEX, "-Dchildpod.clock-offset-ms=" + offset).awaitReady();
             var receiving = DistInfra.startOrchestrator(INDEX)) {
            Thread.sleep(12_000); // both pods own partitions
            // The invoked pod drives the start of the process inline; whoever owns its partition ends it.
            var keys = IntStream.range(0, 30).mapToObj(i -> run + i).toList();
            for (var key : keys) {
                assertThat(SyncCalls.invoke(receiving, "dist-sync-fork", key, Map.of("orderId", key), Duration.ofSeconds(30)).replied()).isTrue();
            }
            Awaitility.await().atMost(DEFAULT_TIMEOUT).until(() -> DistInfra.jdbc().queryForObject(
                    "SELECT count(*) FROM process_entity p JOIN sync_invocation i ON i.process_id = p.id WHERE i.idempotency_key LIKE ? AND p.status = 'COMPLETED'",
                    Integer.class, run + "%") == 30 && pendingOutboxMessages() == 0);
            Thread.sleep(5_000);
            var wrong = DistInfra.jdbc().queryForList("SELECT x.process_id, p.status AS real, x.status AS indexed FROM process_index x "
                    + "JOIN process_entity p ON p.id = x.process_id JOIN sync_invocation i ON i.process_id = p.id "
                    + "WHERE i.idempotency_key LIKE ? AND x.status <> p.status", run + "%");
            return wrong;
        }
    }
}
