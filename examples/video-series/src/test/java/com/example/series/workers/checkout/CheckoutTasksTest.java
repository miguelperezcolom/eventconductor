package com.example.series.workers.checkout;

import com.example.series.fakes.FakeCardGateway;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Deep dive 8 — the checkout handler as written: one charge per key, a decline is final. No engine needed. */
class CheckoutTasksTest {

    private final FakeCardGateway gateway = new FakeCardGateway();
    private final CheckoutTasks tasks = new CheckoutTasks();
    private final CheckoutTasks.Extras clara = new CheckoutTasks.Extras("Clara Novak", "412", "visa-4242", "64.50");

    @Test
    void aRetryWithTheSameKeyFindsTheFirstChargeInsteadOfMakingASecond() throws Exception {
        var charge = tasks.chargeExtras(gateway).handler();
        assertThatThrownBy(() -> charge.handle(clara, context("se-1"))).isInstanceOf(IllegalStateException.class);
        assertThat(charge.handle(clara, context("se-1")).chargeId()).isEqualTo("CH-1001");
        assertThat(gateway.charges()).singleElement().satisfies(c -> assertThat(c).containsEntry("requests", 2));
    }

    @Test
    void aDeclinedCardIsABusinessAnswerThatIsNotRetried() {
        var tom = new CheckoutTasks.Extras("Tom Weber", "118", "visa-0002", "38.00");
        assertThatThrownBy(() -> tasks.chargeExtras(gateway).handler().handle(tom, context("se-2")))
                .isInstanceOfSatisfying(TaskFailure.class, f -> {
                    assertThat(f.code()).isEqualTo("CARD_DECLINED");
                    assertThat(f.retryable()).isFalse();
                });
        assertThat(gateway.charges()).isEmpty();
    }

    @Test
    void theReceiptGoesToTheGuest() throws Exception {
        assertThat(tasks.emailReceipt().handler().handle(clara, context("se-3")).receiptSentTo()).isEqualTo("Clara Novak");
    }

    private static TaskContext context(String taskExecutionId) {
        return new TaskContext() {
            public String taskExecutionId() { return taskExecutionId; }
            public String processId() { return "p"; }
            public String workflowDefinitionId() { return "checkout-extras"; }
            public String stepId() { return "charge-extras"; }
            public boolean isCancelled() { return false; }
            public void progress(String message) { }
        };
    }
}
