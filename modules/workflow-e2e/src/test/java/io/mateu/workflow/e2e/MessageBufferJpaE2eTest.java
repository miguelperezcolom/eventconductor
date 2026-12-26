package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.MessageBuffer;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.out.persistence.BufferedMessageEntityRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Message buffering on the durable path (embedded + JPA, real outbox relay): the early message is a row of
 * {@code buffered_message}, taken (deleted) by the wait that starts later — including when the wait arms on the
 * relay thread while the message is being kept on the caller's.
 */
class MessageBufferJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired MessageBuffer messageBuffer;
    @Autowired BufferedMessageEntityRepository rows;

    private void sendMessage(String messageName, String correlationKey, Variable... variables) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
                new MessageReceived(messageName, correlationKey, List.of(variables))));
    }

    @Test
    void aMessageThatArrivesBeforeTheWaitIsKeptInTheTableAndTakenByIt() {
        worker.on("check", TestWorker.succeed());
        worker.on("confirm", TestWorker.succeed());

        sendMessage("deposit-paid", "bufj-1", new Variable("paymentId", "P-1"));
        assertThat(rows.findAll()).anySatisfy(row -> assertThat(row.getCorrelationKey()).isEqualTo("bufj-1"));

        createProcess("message-buffered", "bufj-1");

        awaitStatus("bufj-1", ProcessStatus.COMPLETED);
        assertThat(process("bufj-1").getVariables())
                .contains(new io.mateu.workflow.domain.aggregates.Variable("paymentId", "P-1"));
        assertThat(rows.findAll()).noneSatisfy(row -> assertThat(row.getCorrelationKey()).isEqualTo("bufj-1"));
        assertThat(worker.invocationsOf("confirm")).isEqualTo(1);
    }

    /** Delivered again while it is kept it is still one; delivered again once a wait took it, nothing is kept. */
    @Test
    void aMessageDeliveredAgainIsKeptOnceAndNotAfterItWasTaken() {
        worker.on("check", TestWorker.succeed());
        worker.on("confirm", TestWorker.succeed());
        var message = new ProcessUpstreamEventCommand(new MessageReceived("deposit-paid", "bufj-again",
                List.of(new Variable("paymentId", "P-1"))).withDeliveryId("upstream-0@12/1"));

        processUpstreamEventUseCase.handle(message);
        processUpstreamEventUseCase.handle(message);
        assertThat(rows.findAll()).filteredOn(row -> "bufj-again".equals(row.getCorrelationKey())).hasSize(1);

        createProcess("message-buffered", "bufj-again");
        awaitStatus("bufj-again", ProcessStatus.COMPLETED);
        processUpstreamEventUseCase.handle(message);
        assertThat(rows.findAll()).noneSatisfy(row -> assertThat(row.getCorrelationKey()).isEqualTo("bufj-again"));
    }

    /** More refused messages than one page of candidates: they stay, and the older one behind them is taken. */
    @Test
    void theMessagesATakerMayNotHaveDoNotHideAnOlderOneInTheTable() {
        sendMessage("deposit-paid", "bufj-refused", new Variable("paymentId", "mine"));
        for (int i = 0; i < 12; i++) {
            sendMessage("deposit-paid", "bufj-refused", new Variable("paymentId", "other"));
        }

        var taken = messageBuffer.find("a-step", "deposit-paid", "bufj-refused", java.time.Duration.ofHours(1),
                message -> message.variables().stream().anyMatch(v -> "mine".equals(v.value())));

        assertThat(messageBuffer.claim(taken.orElseThrow(), "a-step")).isTrue();
        assertThat(rows.findAll()).filteredOn(row -> "bufj-refused".equals(row.getCorrelationKey())).hasSize(12);
        rows.deleteAll();
    }

    @Test
    void aMessageArrivingWhileAnEarlierStepRunsIsKeptForTheWait() {
        var check = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("check", (request, callback, invocation) -> check.set(callback));
        worker.on("confirm", TestWorker.succeed());

        createProcess("message-buffered", "bufj-2");
        await().atMost(TIMEOUT).until(() -> check.get() != null);

        sendMessage("deposit-paid", "bufj-2", new Variable("paymentId", "P-2"));
        check.get().complete();

        awaitStatus("bufj-2", ProcessStatus.COMPLETED);
        assertThat(step("bufj-2", "wait").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
    }

    @Test
    void aWaitWhoseKeyMovesTakesTheMessageKeptForItsNewKey() {
        var renumber = new AtomicReference<TestWorker.WorkerCallback>();
        worker.on("renumber", (request, callback, invocation) -> renumber.set(callback));

        createProcess("message-buffered-moving-key", "bufj-3", new Variable("orderId", "O-1"));
        await().atMost(TIMEOUT).until(() -> renumber.get() != null);

        sendMessage("deposit-paid-by-order", "O-2");
        renumber.get().complete(List.of(TestWorker.var("orderId", "O-2")));

        awaitStatus("bufj-3", ProcessStatus.COMPLETED);
        assertThat(messageBuffer.recent(10, "deposit-paid-by-order")).isEmpty();
    }

    @Test
    void expiredMessagesArePurged() throws InterruptedException {
        sendMessage("short-lived-signal", "bufj-4");
        assertThat(rows.count()).isEqualTo(1);
        Thread.sleep(1_200);

        assertThat(messageBuffer.purgeExpired(io.mateu.workflow.time.EngineClock.instant())).isEqualTo(1);
        assertThat(rows.count()).isZero();
    }
}
