package com.example.doors;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Deep dive 9 — Workers II: one handler, hosted two ways. Plain worker-api code: nothing here knows
 * how the task arrives. The series app compiles this folder in (worker-embedded runs it in the
 * engine's JVM); door-worker/ compiles the same folder into a separate process with worker-remote,
 * which long-polls the engine over HTTP.
 */
@Configuration(proxyBeanMethods = false)
public class DoorTasks {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(DoorTasks.class);

    public record Stay(String guest, String room, String nights) {}

    public record DoorCard(String doorCard, String programmedBy) {}

    /** Serves the step activate-door-card, on topic "doors". */
    @Bean
    TaskRegistration<Stay, DoorCard> activateDoorCard(
            @Value("${spring.application.name}") String app) {
        return new TaskRegistration<>(
                "activate-door-card", 1, "doors",
                Stay.class, DoorCard.class,
                (input, ctx) -> {
                    log.info("Door card for room {} activated: {}",
                            input.room(), input.guest());
                    String card = input.room() + ", " + input.nights() + " nights";
                    // Who ran it: the process this handler is hosted in.
                    return new DoorCard(card, app);
                });
    }
}
