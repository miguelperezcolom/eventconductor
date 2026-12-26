package io.mateu.workflowdist;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.ChildPod;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sagas that fork, wait, retry, fail and are undone, while every pod they started on is killed (SIGKILL).
 * No process is left half way, and no step is dispatched for a second time as a new attempt.
 */
class PodsKilledUnderLoadTest extends AbstractDistTest {

    static final int PROCESSES = 60;

    @BeforeAll
    static void infra() {
        DistInfra.ensureWorkerStarted();
    }

    @Test
    void everySagaIsUndoneWhilePodsDie() throws Exception {
        WorkerStub.on("dist-chaos-saga", "retried", (task, n) -> {
            if (task.attempt() == null || task.attempt() <= 1) {
                WorkerStub.sendStatus(task.taskExecutionId(), TaskStatus.ERROR, task.variables(), task.processId());
            } else {
                WorkerStub.complete(task);
            }
        });
        WorkerStub.on("dist-chaos-saga", "charge", (task, n) ->
                WorkerStub.sendStatus(task.taskExecutionId(), TaskStatus.ERROR, task.variables(), task.processId()));
        var pods = new ArrayList<ChildPod>();
        try {
            for (int i = 0; i < 3; i++) {
                pods.add(ChildPod.start(MessageRedeliveredAfterFailoverTest.quickFailover()));
            }
            pods.forEach(ChildPod::awaitReady);
            var run = "dist-load-" + UUID.randomUUID().toString().substring(0, 8) + "-";
            var keys = IntStream.range(0, PROCESSES).mapToObj(i -> run + i).toList();
            keys.forEach(k -> createProcess("dist-chaos-saga", k));
            for (int i = 0; i < 3; i++) {
                Thread.sleep(2500);
                pods.get(i).kill();
                pods.add(ChildPod.start(MessageRedeliveredAfterFailoverTest.quickFailover()));
            }

            Map<String, Long> statuses = Map.of();
            var deadline = System.currentTimeMillis() + 180_000;
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(1000);
                statuses = DistInfra.jdbc().queryForList("SELECT status FROM process_entity WHERE business_key LIKE ?", String.class, run + "%")
                            .stream().collect(Collectors.groupingBy(s -> s, TreeMap::new, Collectors.counting()));
                if (statuses.getOrDefault("COMPENSATED", 0L) == PROCESSES) {
                    break;
                }
            }
            Thread.sleep(3000);
            var stuck = DistInfra.jdbc().queryForList("SELECT p.business_key, p.status AS process, s.step_id, s.status, s.attempt_count FROM process_entity p"
                    + " JOIN step_execution_entity s ON s.process_id = p.id WHERE p.business_key LIKE ? AND p.status <> 'COMPENSATED'"
                    + " AND s.status NOT IN ('COMPLETED', 'CREATED') ORDER BY 1, 3", run + "%");
            var outbox = DistInfra.jdbc().queryForList("SELECT status, count(*) FROM outbox_message_entity WHERE status <> 'Sent' GROUP BY status");
            var attempts = new TreeMap<String, Integer>();
            var repeated = new TreeMap<String, Integer>();
            for (var id : DistInfra.jdbc().queryForList("SELECT id FROM process_entity WHERE business_key LIKE ?", String.class, run + "%")) {
                var byStep = WorkerStub.receivedFor(id).stream().collect(Collectors.groupingBy(TaskExecutionRequested::stepId));
                byStep.forEach((step, tasks) -> {
                    var distinct = (int) tasks.stream().map(t -> t.taskExecutionId() + "#" + t.attempt()).distinct().count();
                    if (distinct != ("retried".equals(step) ? 2 : 1)) {
                        attempts.put(id + "/" + step, distinct);
                    }
                    if (tasks.size() > distinct) {
                        repeated.merge(step, tasks.size() - distinct, Integer::sum);
                    }
                });
            }
            System.out.println("[dist] tasks sent again after a kill: " + repeated);
            assertThat(statuses).as("every saga undone; stuck: %s", stuck).isEqualTo(Map.of("COMPENSATED", (long) PROCESSES));
            assertThat(outbox).as("outbox").isEmpty();
            assertThat(attempts).as("steps dispatched as a new attempt more than they should").isEmpty();
        } finally {
            pods.forEach(ChildPod::kill);
        }
    }
}
