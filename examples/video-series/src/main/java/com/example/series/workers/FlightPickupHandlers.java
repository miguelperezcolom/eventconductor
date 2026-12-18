package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Season 2, deep dive 11 (WAIT_FOR_MESSAGE): the two workers of {@code flight-pickup}. Deterministic: the driver is
 * sent to the gate the landing message carried; without a landing, the front desk is asked to call the guest.
 */
@Configuration
public class FlightPickupHandlers {

    public record Driver(String driver) {}
    public record Call(String frontDesk) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Driver> sendDriver() {
        return task("send-driver", Driver.class,
                (input, context) -> new Driver("At gate " + input.get("gate") + " for " + input.get("guest")));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Call> callGuest() {
        return task("call-guest", Call.class,
                (input, context) -> new Call("Call " + input.get("guest") + ": " + input.get("flight") + " has not landed"));
    }
}
