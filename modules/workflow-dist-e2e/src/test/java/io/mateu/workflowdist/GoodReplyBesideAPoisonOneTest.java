package io.mateu.workflowdist;

import io.mateu.workflow.dtos.events.integration.*;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A worker's good answer polled together with an event of the same process that cannot be processed. The good one
 * is not defective: it must be applied (as it is when the two arrive in different polls).
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class GoodReplyBesideAPoisonOneTest extends OversizedRecordsSupport {

    static ConfigurableApplicationContext pod;

    @BeforeAll
    static void start() throws Exception {
        DistInfra.ensureWorkerStarted();
        pod = DistInfra.startOrchestrator(Map.of());
        importDefinitions(pod, "oversized-pair");
    }

    @AfterAll
    static void stop() {
        pod.close();
    }

    private void reply(String key, boolean samePoll) throws Exception {
        WorkerStub.on("oversized-pair", "a", WorkerStub::silent);
        createProcess("oversized-pair", key);
        Awaitility.await().atMost(PATIENCE).until(() -> processStatus(key).isPresent()
                && WorkerStub.receivedFor(processId(key)).stream().anyMatch(r -> r.stepId().equals("a")));
        var pid = processId(key);
        var task = WorkerStub.receivedFor(pid).getFirst();
        // An operator's retry of a step that is not there any more (a stale page), and the worker's answer.
        var stale = json(new RetryStepExecutionRequested("gone-step-execution", pid));
        var good = json(new TaskStatusChanged(task.taskExecutionId(), TaskStatus.COMPLETED, List.of(), pid, false, task.attempt()));
        try (var producer = producer(Map.of("linger.ms", 300))) {
            producer.send(new ProducerRecord<>("upstream", pid, stale));
            if (!samePoll) {
                producer.flush();
                Thread.sleep(5_000);
            }
            producer.send(new ProducerRecord<>("upstream", pid, good));
            producer.flush();
        }
        var status = statusesAfterWaiting(List.of(key), java.time.Duration.ofSeconds(60));
        System.out.println("[oversized] " + status + " " + stepStatuses(key) + " dead=" + deadLetters().stream()
                .filter(d -> d.contains(pid)).toList());
        assertThat(status.get(key)).as("steps %s", stepStatuses(key)).isEqualTo("COMPLETED");
    }

    @Test
    void a_control_inDifferentPolls() throws Exception {
        reply("case-a05-apart", false);
    }

    @Test
    void b_inTheSamePoll() throws Exception {
        reply("case-a05-together", true);
    }
}
