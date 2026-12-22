package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * Deep dive 17 (PROCESS): the workers of {@code group-checkin} and its child {@code room-checkin}. Deterministic: a
 * key is the room's number with a prefix, and room 999 does not exist, a final failure.
 */
@Configuration
public class GroupCheckinHandlers {

    public record Registered(String registration) {}

    public record RoomKey(String keyId) {}

    public record Welcomed(String welcomed) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    public TaskRegistration<Map<String, Object>, Registered> registerOccupant() {
        return task("register-occupant", Registered.class, (input, context) -> {
            if ("999".equals(String.valueOf(input.get("number")))) {
                throw new TaskFailure("UNKNOWN_ROOM", "The hotel has no room 999", false);
            }
            return new Registered("REG-" + input.get("number"));
        });
    }

    @Bean
    public TaskRegistration<Map<String, Object>, RoomKey> cutKey() {
        return task("cut-key", RoomKey.class, (input, context) -> new RoomKey("KEY-" + input.get("number")));
    }

    @Bean
    public TaskRegistration<Map<String, Object>, Welcomed> welcomeGroup() {
        return task("welcome-group", Welcomed.class,
                (input, context) -> new Welcomed(String.valueOf(input.get("keys"))));
    }
}
