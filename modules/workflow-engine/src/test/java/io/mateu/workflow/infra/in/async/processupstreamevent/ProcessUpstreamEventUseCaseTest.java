package io.mateu.workflow.infra.in.async.processupstreamevent;

import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.ddd.DomainEventHandler;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.input.InputLimits;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProcessUpstreamEventUseCaseTest {

    @Mock DomainEventHandler<DomainEvent> handler;

    ProcessUpstreamEventUseCase useCase;

    @BeforeEach
    void setUp() {
        useCase = new ProcessUpstreamEventUseCase(List.of(handler));
    }

    @Test
    void callsHandlerWhenItCanHandle() {
        var event = new ProcessCreationRequested("wd-1", "BK", List.of());
        when(handler.canHandle(event)).thenReturn(true);

        useCase.handle(new ProcessUpstreamEventCommand(event));

        verify(handler).handle(event);
    }

    @Test
    void skipsHandlerWhenItCannotHandle() {
        var event = new ProcessCreationRequested("wd-1", "BK", List.of());
        when(handler.canHandle(event)).thenReturn(false);

        useCase.handle(new ProcessUpstreamEventCommand(event));

        verify(handler, never()).handle(any());
    }

    /**
     * The contract changed here, on purpose. This used to swallow a handler failure and carry on,
     * which is how an event the engine could not process disappeared: logged once, never retried,
     * never parked. What to do about a failure depends on how the event arrived — redeliver it if
     * the environment was at fault, park it on the dead-letter destination if the event itself is
     * defective — and only the caller knows that.
     */
    @Test
    void letsAHandlerFailureOutToWhoeverDeliveredTheEvent() {
        var event = new ProcessCreationRequested("wd-1", "BK", List.of());
        when(handler.canHandle(event)).thenReturn(true);
        doThrow(new RuntimeException("handler error")).when(handler).handle(event);

        assertThatThrownBy(() -> useCase.handle(new ProcessUpstreamEventCommand(event)))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("handler error");
    }

    /**
     * The front door's size check, and where it sits: <em>before</em> the handlers, so an absurd
     * event costs nothing beyond the parse that delivered it. Thrown rather than logged for the same
     * reason a handler failure is — under Kafka the consumer parks it on the dead-letter destination,
     * because an event this size will be this size on every redelivery.
     */
    @Test
    void anEventCarryingSomethingAbsurdNeverReachesAHandler() {
        var event = new ProcessCreationRequested("wd-1", "BK",
                List.of(new Variable("payload", "x".repeat(InputLimits.MAX_VALUE_LENGTH + 1))));

        assertThatThrownBy(() -> useCase.handle(new ProcessUpstreamEventCommand(event)))
                .isInstanceOf(InputLimits.InputRejectedException.class)
                .hasMessageContaining("payload");

        verify(handler, never()).handle(any());
        verify(handler, never()).canHandle(any());
    }

    /**
     * The one refusal that is not only the caller's business. A worker's completion over the limits (a Kafka
     * worker's, which nothing checks before the topic) used to be thrown like any other absurd event: parked
     * on the dead-letter destination while its step waited for an answer that could never be accepted. The
     * task is failed with the refusal as its reason instead.
     */
    @Test
    void aWorkersCompletionOverTheLimitsFailsItsTaskInsteadOfBeingThrown() {
        when(handler.canHandle(any())).thenReturn(true);
        var completion = new TaskStatusChanged("se-1", TaskStatus.COMPLETED,
                List.of(new Variable("blob", "x".repeat(InputLimits.MAX_VALUE_LENGTH + 1))), "p-1", false, 2);

        useCase.handle(new ProcessUpstreamEventCommand(completion));

        var handled = org.mockito.ArgumentCaptor.forClass(DomainEvent.class);
        verify(handler, times(2)).handle(handled.capture());
        var log = (TaskLogEmitted) handled.getAllValues().get(0);
        assertThat(log.taskExecutionId()).isEqualTo("se-1");
        assertThat(log.messageType()).isEqualTo(MessageType.Error);
        assertThat(log.message()).startsWith("[non-retryable] WORKER_REPLY_REJECTED: ").contains("variable 'blob'");
        var failure = (TaskStatusChanged) handled.getAllValues().get(1);
        assertThat(failure.status()).isEqualTo(TaskStatus.ERROR);
        assertThat(failure.nonRetryable()).isTrue();
        assertThat(failure.attempt()).isEqualTo(2);
        assertThat(failure.processId()).isEqualTo("p-1");
        assertThat(failure.variables()).isEmpty();
    }

    /** A failure reported with too much keeps the worker's word on whether it may be retried. */
    @Test
    void aWorkersFailureOverTheLimitsStillFailsItsTaskAsRetryableAsItSaid() {
        when(handler.canHandle(any())).thenReturn(true);
        var failed = new TaskStatusChanged("se-1", TaskStatus.ERROR,
                List.of(new Variable("blob", "x".repeat(InputLimits.MAX_VALUE_LENGTH + 1))), "p-1", false, 1);

        useCase.handle(new ProcessUpstreamEventCommand(failed));

        var handled = org.mockito.ArgumentCaptor.forClass(DomainEvent.class);
        verify(handler, times(2)).handle(handled.capture());
        assertThat(((TaskLogEmitted) handled.getAllValues().get(0)).message()).startsWith("WORKER_REPLY_REJECTED: ");
        assertThat(((TaskStatusChanged) handled.getAllValues().get(1)).nonRetryable()).isFalse();
    }

    /** A report while the task runs is not its answer: refused as before, the task goes on. */
    @Test
    void aMidTaskReportOverTheLimitsIsStillThrown() {
        var update = new TaskStatusChanged("se-1", TaskStatus.RUNNING,
                List.of(new Variable("blob", "x".repeat(InputLimits.MAX_VALUE_LENGTH + 1))), "p-1", false, 1);

        assertThatThrownBy(() -> useCase.handle(new ProcessUpstreamEventCommand(update)))
                .isInstanceOf(InputLimits.InputRejectedException.class);
        verify(handler, never()).handle(any());
    }

    /** When it is the task's own id that is refused there is no task to fail: thrown, as before. */
    @Test
    void aReplyWhoseIdentifiersAreRefusedIsStillThrown() {
        var reply = new TaskStatusChanged("x".repeat(InputLimits.MAX_IDENTIFIER_LENGTH + 1), TaskStatus.COMPLETED,
                List.of(), "p-1", false, 1);

        assertThatThrownBy(() -> useCase.handle(new ProcessUpstreamEventCommand(reply)))
                .isInstanceOf(InputLimits.InputRejectedException.class);
        verify(handler, never()).handle(any());
    }

    private static TaskStatusChanged answering(TaskStatus status, String value) {
        return new TaskStatusChanged("se-1", status, List.of(new Variable("note", value)), "p-1", false, 1);
    }

    private ProcessUpstreamEventUseCase withKeys() {
        return new ProcessUpstreamEventUseCase(List.of(handler), new io.mateu.workflow.application.services.VariableProtection(
                io.mateu.workflow.application.services.SensitiveFixtures.policies(
                        io.mateu.workflow.application.services.SensitiveFixtures.keys(), null, null)));
    }

    /** No key will ever open it, so the step would wait for good for an answer that cannot be read. */
    @Test
    void anAnswerWithAValueThatCanNeverBeOpenedFailsItsTask() {
        when(handler.canHandle(any())).thenReturn(true);

        withKeys().handle(new ProcessUpstreamEventCommand(answering(TaskStatus.COMPLETED, "ec:enc:v1:not sealed")));

        var handled = org.mockito.ArgumentCaptor.forClass(DomainEvent.class);
        verify(handler, times(2)).handle(handled.capture());
        assertThat(((TaskLogEmitted) handled.getAllValues().get(0)).message())
                .startsWith("[non-retryable] WORKER_REPLY_REJECTED: ").doesNotContain("not sealed");
        assertThat(((TaskStatusChanged) handled.getAllValues().get(1)).status()).isEqualTo(TaskStatus.ERROR);
    }

    @Test
    void aReportWithAValueThatCanNeverBeOpenedIsRefusedAndTheTaskGoesOn() {
        assertThatThrownBy(() -> withKeys().handle(new ProcessUpstreamEventCommand(answering(TaskStatus.RUNNING, "ec:enc:v1:not sealed"))))
                .isInstanceOf(InputLimits.InputRejectedException.class);
        verify(handler, never()).handle(any());
    }

    /** That one opens when its key is back: it is kept by whoever delivered it, to be sent again. */
    @Test
    void anAnswerWhoseKeyIsMissingIsRefusedAndDoesNotFailItsTask() {
        assertThatThrownBy(() -> withKeys().handle(new ProcessUpstreamEventCommand(answering(TaskStatus.COMPLETED, "ec:enc:v1:former:AAAA"))))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("former");
        verify(handler, never()).handle(any());
    }

    /** The event is logged before its size is judged, so the line must not be as large as what it carries. */
    @Test
    void anEnormousEventIsNotAnEnormousLogLine() {
        var line = ProcessUpstreamEventUseCase.abbreviated("x".repeat(InputLimits.MAX_VALUE_LENGTH + 1));

        org.assertj.core.api.Assertions.assertThat(line)
                .hasSizeLessThan(ProcessUpstreamEventUseCase.LOGGED_EVENT_LENGTH + 100)
                .endsWith("(" + (InputLimits.MAX_VALUE_LENGTH + 1) + " characters)");
        org.assertj.core.api.Assertions.assertThat(ProcessUpstreamEventUseCase.abbreviated("small")).isEqualTo("small");
    }
}
