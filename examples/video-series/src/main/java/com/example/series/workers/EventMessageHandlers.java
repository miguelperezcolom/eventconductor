package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Deep dive 15 (PUBLISH_EVENT and SEND_MESSAGE): the two workers of {@code booking-confirmed} and
 * {@code spa-hold}. Deterministic: the confirmation is the booking reference with a prefix, and the treatment
 * is booked for the first afternoon of the stay.
 */
@Configuration
public class EventMessageHandlers {

    public record Confirmed(String confirmation) {}

    public record TreatmentBooked(String treatment, String treatmentAt) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Bean
    public TaskRegistration<Map<String, Object>, Confirmed> confirmBooking() {
        TaskHandler<Map<String, Object>, Confirmed> handler =
                (input, context) -> new Confirmed("CNF-" + String.valueOf(input.get("bookingRef")).replace("BK-", ""));
        return new TaskRegistration<>("confirm-booking", 1, "hotel", (Class) Map.class, Confirmed.class, handler);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Bean
    public TaskRegistration<Map<String, Object>, TreatmentBooked> spaBookTreatment() {
        TaskHandler<Map<String, Object>, TreatmentBooked> handler = (input, context) ->
                new TreatmentBooked(String.valueOf(input.get("treatment")), input.get("checkIn") + " 16:00");
        return new TaskRegistration<>("spa-book-treatment", 1, "hotel", (Class) Map.class, TreatmentBooked.class, handler);
    }
}
