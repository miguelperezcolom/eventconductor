package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Deep dive 12 (TRANSFORM), {@code welcome-message}: the only worker of the flow sends the welcome the
 * TRANSFORM step wrote. It reads the shaped variables (guest, greeting) — never the raw booking, which the
 * TRANSFORM removed.
 */
@Configuration
public class TransformHandlers {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TransformHandlers.class);

    public record Welcomed(String sentTo) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Bean
    TaskRegistration<Map<String, Object>, Welcomed> sendWelcome() {
        TaskHandler<Map<String, Object>, Welcomed> handler = (input, context) -> {
            log.info("Welcome sent to {}: {}", input.get("guest"), input.get("greeting"));
            return new Welcomed(String.valueOf(input.get("guest")));
        };
        return new TaskRegistration<>("send-welcome", 1, "hotel", (Class) Map.class, Welcomed.class, handler);
    }
}
