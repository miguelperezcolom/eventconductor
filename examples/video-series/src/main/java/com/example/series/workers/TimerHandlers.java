package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Deep dive 10 (TIMER), {@code pre-arrival}: the two workers between the timers. Deterministic, so a recorded run
 * looks the same every time.
 * <ul>
 *   <li>{@code remind-balance}: tells the guest the balance is due before arrival.</li>
 *   <li>{@code check-balance}: a day later, reads the balance for the front desk — here, always paid.</li>
 * </ul>
 */
@Configuration
public class TimerHandlers {

    public record Reminder(String remindedTo) {}
    public record Balance(String balance) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Reminder> remindBalance() {
        return task("remind-balance", Reminder.class, (input, context) -> new Reminder(String.valueOf(input.get("guest"))));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Balance> checkBalance() {
        return task("check-balance", Balance.class, (input, context) -> new Balance("paid"));
    }
}
