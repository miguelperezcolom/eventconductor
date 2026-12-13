package com.example.greetings;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The task handlers, written once. Nothing here knows whether it runs inside the engine (worker-embedded)
 * or in a separate process (worker-remote): an application imports this configuration and picks the
 * transport with its dependencies and properties.
 */
@Configuration(proxyBeanMethods = false)
public class GreetingTasks {

    public record GreetIn(String name) {
    }

    public record GreetOut(String greeting) {
    }

    /** Serves the ACTION step {@code greet} on topic {@code greetings}. */
    @Bean
    public TaskRegistration<GreetIn, GreetOut> greet() {
        return new TaskRegistration<>("greet", 1, "greetings", GreetIn.class, GreetOut.class,
                (TaskHandler<GreetIn, GreetOut>) (input, context) -> {
                    if (input.name() == null || input.name().isBlank()) {
                        // A declared business failure: final, so the step does not spend its retries.
                        throw new TaskFailure("NO_NAME", "who should I greet?", false);
                    }
                    return new GreetOut("Hello, " + input.name() + "!");
                });
    }
}
