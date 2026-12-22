package com.example.series.workers;

import com.example.series.fakes.FakeCardGuarantees;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Deep dive 7, incidents ({@code card-guarantee}, {@code group-guarantee}). Every booking is guaranteed with the
 * guest's card before arrival. While the payment provider is down ({@link FakeCardGuarantees}) the guarantee fails
 * — a passing failure, retried until the retries run out — and a card ending in 0002 is declined, which no retry
 * fixes. None of these workers ever cancels a booking: a failed guarantee waits for an operator.
 */
@Configuration
public class IncidentHandlers {

    public record Guarantee(String guaranteeId) {}
    public record Confirmed(String confirmedTo) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Guarantee> guaranteeCard(FakeCardGuarantees provider) {
        return task("guarantee-card", Guarantee.class, (input, context) -> {
            String booking = String.valueOf(input.get("booking"));
            String card = String.valueOf(input.get("card"));
            return switch (provider.guarantee(card)) {
                case GUARANTEED -> new Guarantee(provider.reference());
                case UNAVAILABLE -> throw new TaskFailure("PROVIDER_UNAVAILABLE",
                        "Payment provider unavailable (HTTP 503) for booking " + booking, true);
                case DECLINED -> throw new TaskFailure("CARD_DECLINED",
                        "Card " + card + " declined by the issuer", false);
            };
        });
    }

    @Bean
    TaskRegistration<Map<String, Object>, Confirmed> confirmCard() {
        return task("confirm-card", Confirmed.class, (input, context) -> new Confirmed(String.valueOf(input.get("guest"))));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Confirmed> confirmGroup() {
        return task("confirm-group", Confirmed.class, (input, context) -> new Confirmed(String.valueOf(input.get("guest"))));
    }
}
