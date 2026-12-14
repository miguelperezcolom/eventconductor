package io.mateu.workflow.worker.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.worker.api.ReplyNotAcceptedException;
import java.util.List;
import org.junit.jupiter.api.Test;

class WorkerReplySinkTest {

    private final RecordingStreamOperations bridge = new RecordingStreamOperations();
    private final WorkerReplySink sink = new WorkerReplySink(bridge);
    private final TaskExecutionRequested task =
            new TaskExecutionRequested("tx-1", "p-1", "wf", "step", "place-order@1", List.of());

    @Test
    void completed_sends_a_completed_status_upstream_with_the_output() {
        sink.completed(task, List.of(new Variable("total", "30")));

        assertThat(bridge.sent).hasSize(1);
        assertThat(bridge.sent.get(0).binding()).isEqualTo("upstream");
        var reply = (TaskStatusChanged) bridge.sent.get(0).payload();
        assertThat(reply.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(reply.taskExecutionId()).isEqualTo("tx-1");
        assertThat(reply.processId()).isEqualTo("p-1");
        assertThat(reply.variables()).containsExactly(new Variable("total", "30"));
    }

    @Test
    void running_sends_a_running_status_upstream() {
        sink.running(task);

        var reply = (TaskStatusChanged) bridge.sent.get(0).payload();
        assertThat(reply.status()).isEqualTo(TaskStatus.RUNNING);
    }

    @Test
    void failed_sends_the_reason_as_a_log_then_an_error_status() {
        sink.failed(task, List.of(), "OUT_OF_STOCK");

        assertThat(bridge.sent).hasSize(2);
        assertThat(bridge.sent.get(0).payload()).isInstanceOf(TaskLogEmitted.class);
        var log = (TaskLogEmitted) bridge.sent.get(0).payload();
        assertThat(log.message()).isEqualTo("OUT_OF_STOCK");
        var status = (TaskStatusChanged) bridge.sent.get(1).payload();
        assertThat(status.status()).isEqualTo(TaskStatus.ERROR);
    }

    @Test
    void a_broker_that_refuses_the_reply_is_reported_for_redelivery() {
        bridge.accept = false; // WorkerReply exhausts its retries and throws

        assertThatThrownBy(() -> sink.completed(task, List.of()))
                .isInstanceOf(ReplyNotAcceptedException.class);
    }

    @Test
    void a_log_line_goes_upstream_with_its_level() {
        sink.logged(task, io.mateu.workflow.dtos.MessageType.Warning, "slow upstream");

        var log = (TaskLogEmitted) bridge.sent.get(0).payload();
        assertThat(bridge.sent.get(0).binding()).isEqualTo("upstream");
        assertThat(log.taskExecutionId()).isEqualTo("tx-1");
        assertThat(log.messageType()).isEqualTo(io.mateu.workflow.dtos.MessageType.Warning);
        assertThat(log.message()).isEqualTo("slow upstream");
    }

    @Test
    void a_resource_goes_upstream_as_a_link() {
        sink.resourceCreated(task, "Invoice", "https://example.com/i.pdf");

        var resource = (io.mateu.workflow.dtos.events.integration.TaskResourceCreated) bridge.sent.get(0).payload();
        assertThat(resource.taskExecutionId()).isEqualTo("tx-1");
        assertThat(resource.resourceId()).isNotBlank();
        assertThat(resource.resourceType()).isEqualTo("link");
        assertThat(resource.resourceName()).isEqualTo("Invoice");
        assertThat(resource.resourceUrl()).isEqualTo("https://example.com/i.pdf");
    }

    @Test
    void a_variable_update_is_a_keyed_running_report_carrying_them() {
        var attempt = new TaskExecutionRequested("tx-2", "p-1", "wf", "step", "t@1", List.of(), 3, null, null);

        sink.variablesUpdated(attempt, List.of(new Variable("progress", "50")));

        var reply = (TaskStatusChanged) bridge.sent.get(0).payload();
        assertThat(reply.status()).isEqualTo(TaskStatus.RUNNING);
        assertThat(reply.processId()).isEqualTo("p-1");
        assertThat(reply.attempt()).isEqualTo(3);
        assertThat(reply.variables()).containsExactly(new Variable("progress", "50"));
    }
}
