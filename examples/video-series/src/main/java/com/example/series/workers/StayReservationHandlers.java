package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Instant;

/**
 * Chapter 15 — the workers of {@code reserve-stay} (step groups). Deterministic, so a recorded run looks the same
 * every time: the hotel cannot confirm a {@code sea-view} room (it sold the last one), and a refund to a
 * {@code closed} card bounces. Both are business failures, final: retrying would not change the answer.
 */
@Configuration
public class StayReservationHandlers {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StayReservationHandlers.class);

    public record StayInput(String guest, String room, String card, Integer deposit) {}
    public record Hold(String holdId) {}
    public record Deposit(String depositId) {}
    public record Confirmation(String confirmation) {}
    public record Done(String doneAt) {}

    private static <O> TaskRegistration<StayInput, O> task(String id, Class<O> out,
                                                           io.mateu.workflow.worker.api.TaskHandler<StayInput, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", StayInput.class, out, handler);
    }

    private static Done done(String what, StayInput input) {
        log.info("{} for {}", what, input.guest());
        return new Done(Instant.now().toString());
    }

    @Bean
    TaskRegistration<StayInput, Hold> holdRoom() {
        return task("hold-room", Hold.class, (input, context) -> new Hold("HOLD-" + input.guest()));
    }

    @Bean
    TaskRegistration<StayInput, Deposit> chargeDeposit() {
        return task("charge-deposit", Deposit.class, (input, context) -> new Deposit("DEP-" + input.guest()));
    }

    @Bean
    TaskRegistration<StayInput, Confirmation> confirmStay() {
        return task("confirm-stay", Confirmation.class, (input, context) -> {
            if ("sea-view".equals(input.room())) {
                throw new TaskFailure("SOLD_OUT", "The hotel sold its last sea-view room", false);
            }
            return new Confirmation("CONF-" + input.guest());
        });
    }

    @Bean
    TaskRegistration<StayInput, Done> releaseHold() {
        return task("release-hold", Done.class, (input, context) -> done("Released the room", input));
    }

    @Bean
    TaskRegistration<StayInput, Done> refundDeposit() {
        return task("refund-deposit", Done.class, (input, context) -> {
            if ("closed".equals(input.card())) {
                throw new TaskFailure("CARD_CLOSED", "The card was closed: the refund bounced", false);
            }
            return done("Refunded the deposit", input);
        });
    }

    @Bean
    TaskRegistration<StayInput, Done> refundByHand() {
        return task("refund-by-hand", Done.class, (input, context) -> done("Asked accounts to refund by hand", input));
    }

    @Bean
    TaskRegistration<StayInput, Done> offerAlternatives() {
        return task("offer-alternatives", Done.class, (input, context) -> done("Offered other rooms", input));
    }

    @Bean
    TaskRegistration<StayInput, Done> askFrontDesk() {
        return task("ask-front-desk", Done.class, (input, context) -> done("Asked the front desk to call the hotel", input));
    }
}
