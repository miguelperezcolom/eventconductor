package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Season 2, deep dive 6 (USER_TASK): the one worker of {@code goodwill-gesture}, which tells the guest what a
 * manager decided. Deterministic, so a recorded run looks the same every time.
 */
@Configuration
public class UserTaskHandlers {

    public record Told(String toldGuest) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Told> tellGuest() {
        return task("tell-guest", Told.class, (input, context) -> new Told(
                "true".equals(String.valueOf(input.get("approved")))
                        ? input.get("guest") + ": " + input.get("gesture") + ", with our apologies"
                        : input.get("guest") + ": our apologies"));
    }
}
