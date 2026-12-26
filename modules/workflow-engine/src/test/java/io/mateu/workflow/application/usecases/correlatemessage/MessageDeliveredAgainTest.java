package io.mateu.workflow.application.usecases.correlatemessage;

import io.mateu.workflow.application.out.EventReceiptRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowTracing;
import io.mateu.workflow.application.services.MessageBuffer;
import io.mateu.workflow.application.services.ProcessTrace;
import io.mateu.workflow.application.services.messagerouting.MessageRoutingMetrics;
import io.mateu.workflow.application.services.messagerouting.WaitingMessageFilter;
import io.mateu.workflow.application.usecases.correlatemessage.completemessagestep.CompleteMessageStepCommand;
import io.mateu.workflow.application.usecases.correlatemessage.completemessagestep.CompleteMessageStepHandler;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.infra.out.memory.InMemoryMessageDeliveryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A message delivered again goes to the steps it was for and to no other; a second message just like it is another. */
class MessageDeliveredAgainTest {

    private final StepExecutionRepository steps = mock(StepExecutionRepository.class);
    private final CompleteMessageStepHandler handler = mock(CompleteMessageStepHandler.class);
    private final MessageBuffer buffer = mock(MessageBuffer.class);
    private String crashOn;
    private final List<String> completed = new ArrayList<>();
    private final CorrelateMessageUseCase useCase = new CorrelateMessageUseCase(steps, handler, WorkflowTracing.NOOP,
            new ProcessTrace(1.0), mock(MessageRoutingMetrics.class), mock(WaitingMessageFilter.class),
            mock(EventReceiptRepository.class));

    @BeforeEach
    void wiring() {
        useCase.messageDeliveries = new InMemoryMessageDeliveryRepository();
        useCase.messageBuffer = buffer;
        when(useCase.waitingMessageFilter.mightBeWaitingFor(any(), any())).thenReturn(true);
        when(handler.handle(any())).thenAnswer(call -> {
            var step = call.<CompleteMessageStepCommand>getArgument(0).stepExecutionId();
            if (step.equals(crashOn)) {
                throw new IllegalStateException("crash");
            }
            return completed.add(step);
        });
    }

    private void waiting(String... ids) {
        when(steps.findWaitingForMessage("paid", "B-1")).thenReturn(Arrays.stream(ids).map(id -> StepExecution.builder()
                .id(id).processId("p-1").status(StepExecutionStatus.PENDING).build()).toList());
    }

    private static CorrelateMessageCommand paid(String deliveryId) {
        return new CorrelateMessageCommand("paid", "B-1", List.of(), null, null, deliveryId);
    }

    @Test
    void theSameDeliveryDoesNotCompleteTheNextWait() {
        waiting("deposit");
        useCase.handle(paid("upstream-0@7/1"));
        waiting("balance");
        useCase.handle(paid("upstream-0@7/1"));
        assertThat(completed).containsExactly("deposit");
    }

    @Test
    void anotherMessageJustLikeItDoes() {
        waiting("deposit");
        useCase.handle(paid("upstream-0@7/1"));
        waiting("balance");
        useCase.handle(paid("upstream-0@8/1"));
        assertThat(completed).containsExactly("deposit", "balance");
    }

    @Test
    void theOnesItWasForAndDidNotReachAreCompleted() {
        waiting("first", "second");
        crashOn = "second";
        assertThrows(IllegalStateException.class, () -> useCase.handle(paid("d")));
        crashOn = null;
        waiting("second", "later");
        useCase.handle(paid("d"));
        assertThat(completed).containsExactly("first", "second");
    }

    @Test
    void aDeliveryAlreadyTakenIsNotKeptForLater() {
        when(buffer.ttlFor("paid")).thenReturn(Duration.ofHours(1));
        waiting("deposit");
        useCase.handle(paid("d"));
        waiting();
        useCase.handle(paid("d"));
        verify(buffer, never()).keep(any(), any(), anyString());
        useCase.handle(paid("e"));
        verify(buffer, times(1)).keep(any(), any(), anyString());
    }

    @Test
    void withoutAnIdEveryDeliveryIsAMessage() {
        waiting("deposit");
        useCase.handle(paid(null));
        waiting("balance");
        useCase.handle(paid(null));
        assertThat(completed).containsExactly("deposit", "balance");
    }
}
