package io.mateu.workflow.worker;

import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.StepsInjected;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.util.MimeType;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What this class has to get right is the unhappy path: a refused reply must not be dropped, and
 * a reply that cannot be published at all must fail loudly enough that the offset is not
 * committed. The happy path is one line and is the least interesting thing here.
 */
class WorkerReplyTest {

    private static final TaskExecutionRequested TASK = new TaskExecutionRequested(
            "task-1", "process-1", "wf", "s1", "", List.of());

    @Test
    void publishesTheReplyOnTheUpstreamBinding() {
        var bridge = new RecordingBridge(true);

        WorkerReply.completed(bridge, TASK, List.of(new Variable("total", "7")));

        assertThat(bridge.bindings).containsExactly("upstream");
        var reply = (TaskStatusChanged) bridge.payloads.getFirst();
        assertThat(reply.taskExecutionId()).isEqualTo("task-1");
        assertThat(reply.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(reply.variables()).extracting(Variable::name).containsExactly("total");
    }

    @Test
    void echoesTheProcessSoTheReplyIsRoutedToItsOwner() {
        // The partition key is the process. Without it the reply lands wherever the partitioner
        // puts it and the pod that owns the process never sees it.
        var bridge = new RecordingBridge(true);

        WorkerReply.running(bridge, TASK);

        assertThat(((TaskStatusChanged) bridge.payloads.getFirst()).partitionKey())
                .isEqualTo("process-1");
    }

    @Test
    void reportsFailureWithTheErrorStatus() {
        var bridge = new RecordingBridge(true);

        WorkerReply.failed(bridge, TASK, List.of());

        assertThat(((TaskStatusChanged) bridge.payloads.getFirst()).status())
                .isEqualTo(TaskStatus.ERROR);
    }

    /**
     * The reason has to travel, because until this overload existed it could not: the reply
     * carries a status and variables and no message, so a kafka-mode failure reached the process
     * log as "Task status changed to ERROR" and nothing else.
     */
    @Test
    void failedWithAReasonSendsTheReasonAsALogLineBeforeTheFailure() {
        var bridge = new RecordingBridge(true);

        WorkerReply.failed(bridge, TASK, List.of(), "IllegalArgumentException: no handler for 'greet'");

        assertThat(bridge.bindings).containsExactly("upstream", "upstream");
        assertThat(bridge.payloads).hasSize(2);
        // The log first: both sends throw on a refusal, so a broker that will not take the reason
        // fails before anything has been reported at all, and the task is simply redelivered.
        var log = (TaskLogEmitted) bridge.payloads.get(0);
        assertThat(log.taskExecutionId()).isEqualTo("task-1");
        assertThat(log.messageType()).isEqualTo(MessageType.Error);
        assertThat(log.message()).isEqualTo("IllegalArgumentException: no handler for 'greet'");
        assertThat(((TaskStatusChanged) bridge.payloads.get(1)).status()).isEqualTo(TaskStatus.ERROR);
    }

    @Test
    void failedWithABlankReasonBehavesLikeTheThreeArgumentOverload() {
        var bridge = new RecordingBridge(true);

        WorkerReply.failed(bridge, TASK, List.of(), "   ");

        assertThat(bridge.payloads).hasSize(1);
        assertThat(((TaskStatusChanged) bridge.payloads.getFirst()).status()).isEqualTo(TaskStatus.ERROR);
    }

    @Test
    void aRefusedLogLineThrowsBeforeTheFailureIsReported() {
        // Nothing must reach the engine when the reason cannot be published: a failure the engine
        // acts on and nobody can explain is the state this overload exists to end.
        var bridge = new RecordingBridge(false);

        assertThatThrownBy(() -> WorkerReply.failed(bridge, TASK, List.of(), "boom"))
                .isInstanceOf(WorkerReply.ReplyNotAcceptedException.class);

        assertThat(bridge.payloads).allMatch(TaskLogEmitted.class::isInstance);
    }

    @Test
    void injectSendsAWellFormedStepsInjectedOnTheUpstreamBinding() {
        var bridge = new RecordingBridge(true);
        var stepsJson = "[{\"id\":\"task-a\",\"type\":\"ACTION\",\"name\":\"Task A\","
                + "\"topic\":\"work\",\"preconditionStepId\":\"plan\"}]";

        WorkerReply.inject(bridge, TASK, stepsJson);

        assertThat(bridge.bindings).containsExactly("upstream");
        var injection = (StepsInjected) bridge.payloads.getFirst();
        assertThat(injection.taskExecutionId()).isEqualTo("task-1");
        // Keyed on the process, like every other reply, so it reaches the pod that owns it.
        assertThat(injection.processId()).isEqualTo("process-1");
        assertThat(injection.partitionKey()).isEqualTo("process-1");
        assertThat(injection.stepsJson()).isEqualTo(stepsJson);
    }

    @Test
    void injectAndCompleteInjectsFirstThenCompletes() {
        // Order matters: the injected steps must exist before the DYNAMIC step's completion advances
        // the process, so the injection is sent before the completion.
        var bridge = new RecordingBridge(true);

        WorkerReply.injectAndComplete(bridge, TASK, "[]", List.of(new Variable("k", "v")));

        assertThat(bridge.payloads).hasSize(2);
        assertThat(bridge.payloads.get(0)).isInstanceOf(StepsInjected.class);
        var completion = (TaskStatusChanged) bridge.payloads.get(1);
        assertThat(completion.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(completion.variables()).extracting(Variable::name).containsExactly("k");
    }

    @Test
    void throwsWhenTheBrokerNeverAcceptsAnInjection() {
        var bridge = new RecordingBridge(false);

        assertThatThrownBy(() -> WorkerReply.inject(bridge, TASK, "[]"))
                .isInstanceOf(WorkerReply.ReplyNotAcceptedException.class)
                .hasMessageContaining("step injection")
                .hasMessageContaining("task-1")
                .hasMessageContaining("redelivered");
    }

    @Test
    void retriesARefusedSendUntilItIsAccepted() {
        var bridge = new RecordingBridge(false, false, true);

        WorkerReply.completed(bridge, TASK, List.of());

        assertThat(bridge.payloads).hasSize(3);
    }

    @Test
    void throwsWhenTheBrokerNeverAcceptsIt() {
        // The whole point: the listener must fail so the offset is not committed and Kafka
        // redelivers the task. Returning quietly here is what left 3 356 processes stuck.
        var bridge = new RecordingBridge(false);

        assertThatThrownBy(() -> WorkerReply.completed(bridge, TASK, List.of()))
                .isInstanceOf(WorkerReply.ReplyNotAcceptedException.class)
                .hasMessageContaining("task-1")
                .hasMessageContaining("redelivered");
        assertThat(bridge.payloads).hasSizeGreaterThan(1);
    }

    @Test
    void treatsAThrownSendAsARefusal() {
        // A synchronous binding surfaces a broker failure as an exception just as readily as a
        // false return; swallowing one and not the other would leave half the hole open.
        var bridge = new StreamOperations() {
            int attempts;

            @Override
            public boolean send(String binding, Object payload) {
                attempts++;
                throw new IllegalStateException("broker down");
            }

            @Override
            public boolean send(String b, Object p, MimeType m) {
                return send(b, p);
            }

            @Override
            public boolean send(String b, String c, Object p) {
                return send(b, p);
            }

            @Override
            public boolean send(String b, String c, Object p, MimeType m) {
                return send(b, p);
            }

            @Override
            public boolean sendToBinding(String bindingName, Object data) {
                return send(bindingName, data);
            }

            @Override
            public boolean sendToBinding(String bindingName, Object data, MimeType outputContentType) {
                return send(bindingName, data);
            }
        };

        assertThatThrownBy(() -> WorkerReply.completed(bridge, TASK, List.of()))
                .isInstanceOf(WorkerReply.ReplyNotAcceptedException.class)
                .hasRootCauseMessage("broker down");
        assertThat(bridge.attempts).isGreaterThan(1);
    }

    /** Answers each send from a scripted list, repeating the last answer once it runs out. */
    @Test
    void aLogLineWhileRunningIsATaskLogEmittedWithItsLevel() {
        var bridge = new RecordingBridge(true);

        WorkerReply.log(bridge, TASK, MessageType.Warning, "slow upstream");
        WorkerReply.log(bridge, TASK, null, "no level means info");

        var warning = (TaskLogEmitted) bridge.payloads.get(0);
        assertThat(warning.taskExecutionId()).isEqualTo("task-1");
        assertThat(warning.messageType()).isEqualTo(MessageType.Warning);
        assertThat(warning.message()).isEqualTo("slow upstream");
        assertThat(((TaskLogEmitted) bridge.payloads.get(1)).messageType()).isEqualTo(MessageType.Info);
    }

    @Test
    void aResourceIsALinkWithItsOwnId() {
        var bridge = new RecordingBridge(true);

        WorkerReply.resource(bridge, TASK, "invoice", "https://example.com/i/7");
        WorkerReply.resource(bridge, TASK, "invoice", "https://example.com/i/7");

        var first = (io.mateu.workflow.dtos.events.integration.TaskResourceCreated) bridge.payloads.get(0);
        var second = (io.mateu.workflow.dtos.events.integration.TaskResourceCreated) bridge.payloads.get(1);
        assertThat(bridge.bindings).containsExactly("upstream", "upstream");
        assertThat(first.taskExecutionId()).isEqualTo("task-1");
        assertThat(first.resourceType()).isEqualTo(WorkerReply.RESOURCE_TYPE_LINK);
        assertThat(first.resourceName()).isEqualTo("invoice");
        assertThat(first.resourceUrl()).isEqualTo("https://example.com/i/7");
        assertThat(first.resourceId()).isNotBlank().isNotEqualTo(second.resourceId());
    }

    @Test
    void aResourceTheBrokerWillNotTakeIsRefusedLoudly() {
        var bridge = new RecordingBridge(false);

        assertThatThrownBy(() -> WorkerReply.resource(bridge, TASK, "invoice", "https://example.com/i/7"))
                .isInstanceOf(WorkerReply.ReplyNotAcceptedException.class)
                .hasMessageContaining("resource for task task-1");
    }

    @Test
    void variablesWhileRunningTravelOnARunningReport() {
        var bridge = new RecordingBridge(true);

        WorkerReply.variables(bridge, TASK, List.of(new Variable("progress", "40")));

        var reply = (TaskStatusChanged) bridge.payloads.getFirst();
        assertThat(reply.status()).isEqualTo(TaskStatus.RUNNING);
        assertThat(reply.partitionKey()).isEqualTo("process-1");
        assertThat(reply.variables()).extracting(Variable::name).containsExactly("progress");
    }

    private static class RecordingBridge implements StreamOperations {

        private final boolean[] answers;
        final List<String> bindings = new ArrayList<>();
        final List<Object> payloads = new ArrayList<>();

        RecordingBridge(boolean... answers) {
            this.answers = answers;
        }

        @Override
        public boolean send(String binding, Object payload) {
            bindings.add(binding);
            payloads.add(payload);
            return answers[Math.min(payloads.size() - 1, answers.length - 1)];
        }

        @Override
        public boolean send(String binding, Object payload, MimeType mimeType) {
            return send(binding, payload);
        }

        @Override
        public boolean send(String binding, String channel, Object payload) {
            return send(binding, payload);
        }

        @Override
        public boolean send(String binding, String channel, Object payload, MimeType mimeType) {
            return send(binding, payload);
        }

        @Override
        public boolean sendToBinding(String bindingName, Object data) {
            return send(bindingName, data);
        }

        @Override
        public boolean sendToBinding(String bindingName, Object data, MimeType outputContentType) {
            return send(bindingName, data);
        }
    }

    /** Redelivering the task would do its work again, and its result would be refused again. */
    @Test
    void aResultTheBrokerWillNeverTakeFailsTheTaskInsteadOfRepeatingIt() {
        var bridge = new RefusingLargeOnes();

        WorkerReply.completed(bridge, TASK, List.of(new Variable("blob", "x")));

        assertThat(bridge.refused).isEqualTo(1);
        assertThat(((TaskLogEmitted) bridge.payloads.get(0)).message())
                .startsWith("[non-retryable] WORKER_REPLY_REJECTED: ").contains("COMPLETED").contains("too large");
        var failure = (TaskStatusChanged) bridge.payloads.get(1);
        assertThat(failure.status()).isEqualTo(TaskStatus.ERROR);
        assertThat(failure.nonRetryable()).isTrue();
        assertThat(failure.variables()).isEmpty();
        assertThat(failure.processId()).isEqualTo("process-1");
    }

    @Test
    void injectedStepsTheBrokerWillNeverTakeFailTheTaskToo() {
        var bridge = new RefusingLargeOnes();

        WorkerReply.inject(bridge, TASK, "[]");

        assertThat(bridge.payloads).hasSize(2);
        assertThat(((TaskStatusChanged) bridge.payloads.get(1)).status()).isEqualTo(TaskStatus.ERROR);
    }

    /** Takes a log line and a report without variables; says of anything else that it is too large. */
    private static final class RefusingLargeOnes extends RecordingBridge {
        int refused;

        RefusingLargeOnes() {
            super(true);
        }

        @Override
        public boolean send(String bindingName, Object data) {
            if (data instanceof StepsInjected || data instanceof TaskStatusChanged reply && !reply.variables().isEmpty()) {
                refused++;
                throw new IllegalStateException(new org.apache.kafka.common.errors.RecordTooLargeException("too large"));
            }
            return super.send(bindingName, data);
        }
    }
}
