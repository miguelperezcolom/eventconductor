package com.example.series.workers;

import com.example.doors.DoorTasks;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * Deep dive 9 — Workers II. The door-card handler ({@link DoorTasks}, in door-tasks/, compiled into this app
 * and into door-worker/) runs here, in the engine's JVM, unless the {@code remote-doors} profile serves its
 * topic over HTTP. The text to the guest always runs here.
 */
@Configuration
@Import(DoorTasks.class)
public class DoorCardHandlers {

    public record Guest(String guest) {}

    public record Texted(String textedTo) {}

    @Bean
    TaskRegistration<Guest, Texted> textTheGuest() {
        return new TaskRegistration<>("text-the-guest", 1, "hotel", Guest.class, Texted.class,
                (input, ctx) -> new Texted(input.guest()));
    }
}
