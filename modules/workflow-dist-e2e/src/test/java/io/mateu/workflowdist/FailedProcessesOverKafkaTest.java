package io.mateu.workflowdist;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.ProcessOperationsService.ProcessStateConflictException;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.events.integration.RetryProcessRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Who may get a failed process going again through its child, with two orchestrators:
 * the one that is asked is not always the one that does it, so what it takes to decide travels with the command.
 */
class FailedProcessesOverKafkaTest extends AbstractDistTest {

    private static final AuthorizationContext SALES = new AuthorizationContext("eve", List.of(), List.of("namespace:sales"));
    private static final AuthorizationContext BOTH = new AuthorizationContext("dora", List.of(),
            List.of("namespace:sales", "namespace:billing", "billing-admins"));

    private static ConfigurableApplicationContext one;
    private static ConfigurableApplicationContext other;

    /** The tasks nobody has answered yet, by process and step. */
    private final Map<String, TaskExecutionRequested> atWork = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() {
        DistInfra.ensureWorkerStarted();
        Map<String, Object> switches = Map.of("workflow.security.namespaces.enabled", "true",
                "workflow.security.flow-authorization.enabled", "true");
        one = DistInfra.startOrchestrator(switches);
        other = DistInfra.startOrchestrator(switches);
    }

    @AfterAll
    static void stop() {
        one.close();
        other.close();
    }

    @Test
    void pickingAChildUpTakesBeingAllowedToOperateItsParent() {
        holdBack("dist-sales-hotel", "book");
        var key = "trip-" + System.nanoTime();
        DistInfra.publishUpstream(new ProcessCreationRequested("dist-billed-trip", key, List.of(), null, BOTH));
        var trip = idOf(key);
        await().atMost(DEFAULT_TIMEOUT).until(() -> childOf(trip) != null);
        var hotel = childOf(trip);
        awaitAtWork(hotel, "book");
        fail(hotel, "book");
        awaitProcessStatus(key, "ERROR", DEFAULT_TIMEOUT);

        for (var node : List.of(one, other)) {
            assertThatThrownBy(() -> node.getBean(ProcessOperationsService.class).retry(hotel, SALES))
                    .isInstanceOf(ProcessStateConflictException.class).hasMessageNotContaining(trip).hasMessageNotContaining("billing");
        }
        // the command itself, past the check of the node that is asked
        DistInfra.publishUpstream(new RetryProcessRequested(hotel, SALES));
        DistInfra.publishUpstream(new RetryProcessRequested(hotel));
        stillNotAtWork(hotel, "book");
        assertThat(statusOf(hotel)).isEqualTo("ERROR");
        assertThat(statusOf(trip)).isEqualTo("ERROR");

        one.getBean(ProcessOperationsService.class).retry(hotel, BOTH);
        awaitAtWork(hotel, "book");
        WorkerStub.complete(atWork.remove(hotel + "/book"));
        awaitProcessCompleted(key);
        assertThat(WorkerStub.executionCount(hotel, "book")).isEqualTo(2);
        assertThat(DistInfra.jdbc().queryForObject("SELECT count(*) FROM log_message_entity WHERE process_id = ? AND message LIKE '%go-on-with-child%dora%'",
                Integer.class, trip)).isEqualTo(1);
    }

    // ── what the tests are written with ──

    private void holdBack(String definition, String... steps) {
        for (var step : steps) {
            WorkerStub.on(definition, step, (request, n) -> atWork.put(request.processId() + "/" + step, request));
        }
    }

    private void fail(String process, String step) {
        var task = atWork.remove(process + "/" + step);
        WorkerStub.sendStatus(task.taskExecutionId(), TaskStatus.ERROR, List.of(), task.processId());
    }

    private void awaitAtWork(String process, String step) {
        await().atMost(DEFAULT_TIMEOUT).until(() -> atWork.containsKey(process + "/" + step));
    }

    private void stillNotAtWork(String process, String step) {
        await().during(Duration.ofSeconds(4)).atMost(Duration.ofSeconds(8)).until(() -> !atWork.containsKey(process + "/" + step));
    }

    private String idOf(String key) {
        await().atMost(DEFAULT_TIMEOUT).until(() -> processStatus(key).isPresent());
        return processId(key);
    }

    private static String childOf(String parent) {
        return DistInfra.jdbc().queryForList("SELECT c.id FROM process_entity c JOIN step_execution_entity s"
                + " ON c.parent_step_execution_id = s.id WHERE s.process_id = ?", String.class, parent).stream().findFirst().orElse(null);
    }

    private static String statusOf(String process) {
        return DistInfra.jdbc().queryForObject("SELECT status FROM process_entity WHERE id = ?", String.class, process);
    }
}
