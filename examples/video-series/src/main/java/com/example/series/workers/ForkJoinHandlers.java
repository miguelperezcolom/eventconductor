package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Season 2, deep dive 5 (FORK and JOIN): the two worker branches of {@code room-for-arrival}. Deterministic; the
 * third branch (cleaning) waits for housekeeping's message.
 */
@Configuration
public class ForkJoinHandlers {

    public record Minibar(String minibar) {}
    public record WelcomePack(String welcomePack) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Minibar> fillMinibar() {
        return task("fill-minibar", Minibar.class, (input, context) -> new Minibar("stocked"));
    }

    @Bean
    TaskRegistration<Map<String, Object>, WelcomePack> placeWelcomePack() {
        return task("place-welcome-pack", WelcomePack.class,
                (input, context) -> new WelcomePack("Welcome, " + input.get("guest")));
    }
}
