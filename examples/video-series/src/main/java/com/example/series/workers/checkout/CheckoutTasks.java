package com.example.series.workers.checkout;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Deep dive 8 — Workers I: the checkout's workers, written against worker-api alone
 * (plus the gateway they call). Nothing here knows how the task arrives — embedded, over
 * Kafka or from a remote worker — so the same class can be hosted any of those ways.
 */
@Configuration
public class CheckoutTasks {

    /** The task's input: the process variables of the same names. */
    public record Extras(String guest, String room, String card, String amount) {}

    /** The task's output: merged into the process when the step completes. */
    public record Charged(String chargeId) {}

    public record Receipt(String receiptSentTo) {}

    private static <I, O> TaskRegistration<I, O> task(
            String id, Class<I> in, Class<O> out, TaskHandler<I, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", in, out, handler);
    }

    @Bean
    TaskRegistration<Extras, Charged> chargeExtras(CardGateway gateway) {
        return task("charge-extras", Extras.class, Charged.class, (input, ctx) -> {
            // The same on every try of this step: a retry finds the first charge.
            String key = ctx.taskExecutionId();
            // Throws if the gateway does not answer: a passing failure, retried.
            var reply = gateway.charge(key, input.card(), input.amount());
            if (reply.declined()) {
                // A business answer: trying again will not change it.
                throw new TaskFailure("CARD_DECLINED", reply.declinedBecause(),
                        false);
            }
            return new Charged(reply.chargeId());
        });
    }

    @Bean
    TaskRegistration<Extras, Receipt> emailReceipt() {
        return task("email-receipt", Extras.class, Receipt.class,
                (input, ctx) -> new Receipt(input.guest()));
    }

}
