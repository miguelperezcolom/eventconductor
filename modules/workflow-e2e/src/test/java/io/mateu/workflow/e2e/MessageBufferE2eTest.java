package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.MessageBuffer;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A WAIT_FOR_MESSAGE with a {@code buffer} keeps a message that arrives before it is waiting: the payment that
 * lands while the booking is still being checked is not lost, and the wait takes it the moment it starts.
 */
class MessageBufferE2eTest extends AbstractE2eTest {

    @Autowired MessageBuffer messageBuffer;

    private void sendMessage(String messageName, String correlationKey, Variable... variables) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
                new MessageReceived(messageName, correlationKey, List.of(variables))));
    }

    @Test
    void aMessageThatArrivesBeforeTheWaitIsTakenWhenTheWaitStarts() {
        worker.on("check", TestWorker.succeed());
        worker.on("confirm", TestWorker.succeed());

        sendMessage("deposit-paid", "buf-1", new Variable("paymentId", "P-1"));
        assertThat(messageBuffer.recent(10, "deposit-paid"))
                .anySatisfy(m -> assertThat(m.correlationKey()).isEqualTo("buf-1"));

        createProcess("message-buffered", "buf-1");

        assertThat(step("buf-1", "wait").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(process("buf-1").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process("buf-1").getVariables())
                .contains(new io.mateu.workflow.domain.aggregates.Variable("paymentId", "P-1"));
        assertThat(messageBuffer.recent(10, "deposit-paid"))
                .noneSatisfy(m -> assertThat(m.correlationKey()).isEqualTo("buf-1"));
    }

    @Test
    void aMessageArrivingWhileAnEarlierStepRunsIsKeptForTheWait() {
        var check = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("check", (request, callback, invocation) -> check.set(callback));
        worker.on("confirm", TestWorker.succeed());

        createProcess("message-buffered", "buf-2");
        assertThat(step("buf-2", "check").getStatus()).isNotEqualTo(StepExecutionStatus.COMPLETED);

        sendMessage("deposit-paid", "buf-2", new Variable("paymentId", "P-2"));
        check.get().complete();

        assertThat(process("buf-2").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process("buf-2").getVariables())
                .contains(new io.mateu.workflow.domain.aggregates.Variable("paymentId", "P-2"));
    }

    @Test
    void aKeptMessageCompletesOneWaitOnly() {
        worker.on("check", TestWorker.succeed());
        worker.on("confirm", TestWorker.succeed());

        sendMessage("deposit-paid", "buf-3");

        createProcess("message-buffered", "buf-3");
        assertThat(process("buf-3").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("confirm")).isEqualTo(1);
    }

    @Test
    void aWaitWhoseKeyMovesTakesTheMessageKeptForItsNewKey() {
        var renumber = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("renumber", (request, callback, invocation) -> renumber.set(callback));

        createProcess("message-buffered-moving-key", "buf-4", new Variable("orderId", "O-1"));
        assertThat(step("buf-4", "wait").getStatus()).isEqualTo(StepExecutionStatus.PENDING);

        // Paid under the order id the other branch is about to give it: nobody waits for O-2 yet.
        sendMessage("deposit-paid-by-order", "O-2");
        assertThat(step("buf-4", "wait").getStatus()).isEqualTo(StepExecutionStatus.PENDING);

        renumber.get().complete(List.of(TestWorker.var("orderId", "O-2")));

        assertThat(step("buf-4", "wait").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(process("buf-4").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void aMessageKeptLongerThanItsBufferIsNotTaken() throws InterruptedException {
        sendMessage("short-lived-signal", "buf-5");
        Thread.sleep(1_500);

        createProcess("message-buffered-short", "buf-5");

        assertThat(step("buf-5", "wait").getStatus()).isEqualTo(StepExecutionStatus.PENDING);
        sendMessage("short-lived-signal", "buf-5");
        assertThat(process("buf-5").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void aMessageNoBufferedWaitIsForIsStillIgnored() {
        sendMessage("payment-received", "buf-6");

        assertThat(messageBuffer.recent(50, "payment-received")).isEmpty();
    }
}
