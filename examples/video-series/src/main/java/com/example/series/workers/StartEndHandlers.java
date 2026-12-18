package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Season 2, deep dive 4 (START and END) — the workers of {@code date-change}. Deterministic: holding the new dates,
 * charging the difference, and their two compensations, each answering with what it did.
 */
@Configuration
public class StartEndHandlers {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StartEndHandlers.class);

    public record Hold(String holdId) {}
    public record Charge(String chargeId) {}
    public record Done(String done) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Hold> holdNewDates() {
        return task("hold-new-dates", Hold.class, (input, context) -> new Hold("HOLD-" + input.get("room")));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Charge> chargeDifference() {
        return task("charge-difference", Charge.class, (input, context) -> new Charge("PAY-" + input.get("room")));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Done> releaseNewDates() {
        return task("release-new-dates", Done.class, (input, context) -> {
            log.info("Released {}", input.get("holdId"));
            return new Done("released " + input.get("holdId"));
        });
    }

    @Bean
    TaskRegistration<Map<String, Object>, Done> refundDifference() {
        return task("refund-difference", Done.class, (input, context) -> {
            log.info("Refunded {}", input.get("chargeId"));
            return new Done("refunded " + input.get("chargeId"));
        });
    }
}
