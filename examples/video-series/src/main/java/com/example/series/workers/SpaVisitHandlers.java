package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Season 2, deep dive 22 (Relations): the workers of {@code spa-visit}. Deterministic: 10:00 is offered first, then
 * 12:00, then 17:00; the hot-stone room is out of order, so that visit cannot be confirmed.
 */
@Configuration
public class SpaVisitHandlers {

    public record Offer(int offers, String time) {}
    public record Noted(String note) {}
    public record Therapist(String therapist) {}
    public record Confirmation(String confirmation) {}
    public record Phoned(String frontDesk) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Offer> offerTime() {
        return task("offer-time", Offer.class, (input, context) -> {
            int offers = input.get("offers") == null ? 1 : Integer.parseInt(String.valueOf(input.get("offers"))) + 1;
            return new Offer(offers, switch (offers) { case 1 -> "10:00"; case 2 -> "12:00"; default -> "17:00"; });
        });
    }

    @Bean
    TaskRegistration<Map<String, Object>, Noted> noteChange() {
        return task("note-change", Noted.class, (input, context) -> new Noted("Not at " + input.get("time")));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Therapist> holdTherapist() {
        return task("hold-therapist", Therapist.class, (input, context) -> new Therapist("Marta, " + input.get("time")));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Confirmation> confirmVisit() {
        return task("confirm-visit", Confirmation.class, (input, context) -> {
            if ("hot stones".equals(input.get("treatment"))) {
                throw new TaskFailure("ROOM_OUT_OF_ORDER", "The hot-stone room is out of order today", false);
            }
            return new Confirmation(input.get("treatment") + " at " + input.get("time"));
        });
    }

    @Bean
    TaskRegistration<Map<String, Object>, Therapist> freeTherapist() {
        return task("free-therapist", Therapist.class, (input, context) -> new Therapist("free again"));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Phoned> phoneGuest() {
        return task("phone-guest", Phoned.class,
                (input, context) -> new Phoned("Call " + input.get("guest") + ": is " + input.get("time") + " all right?"));
    }
}
