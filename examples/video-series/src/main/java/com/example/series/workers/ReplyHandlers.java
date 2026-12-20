package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Map;

/**
 * Deep dive 16 (REPLY): the workers of {@code restaurant-table}. Deterministic: the terrace restaurant is full at
 * 20:30 and free at any other time; a restaurant the hotel does not have is a final failure. Telling the kitchen
 * takes a few seconds on purpose: the guest has the answer long before.
 */
@Configuration
public class ReplyHandlers {

    static final Duration KITCHEN = Duration.ofSeconds(3);

    public record Found(boolean free, String tableId, String otherTimes) {}

    public record Told(String kitchenTicket) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    public TaskRegistration<Map<String, Object>, Found> findTable() {
        return task("find-table", Found.class, (input, context) -> {
            String restaurant = String.valueOf(input.get("restaurant"));
            if (!"terrace".equals(restaurant)) {
                throw new TaskFailure("UNKNOWN_RESTAURANT", "The hotel has no restaurant called " + restaurant, false);
            }
            return "20:30".equals(input.get("time"))
                    ? new Found(false, "", "19:00, 22:00")
                    : new Found(true, "T-7", "");
        });
    }

    @Bean
    public TaskRegistration<Map<String, Object>, Told> tellKitchen() {
        return task("tell-kitchen", Told.class, (input, context) -> {
            Thread.sleep(KITCHEN.toMillis());
            return new Told("K-" + input.get("tableId"));
        });
    }
}
