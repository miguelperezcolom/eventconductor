package com.example;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerConfig {

    /** "greet" is the step's id: this is what tells the engine that Greet does that step. */
    @Bean
    public TaskRegistration<Greet.Input, Greet.Output> greet() {
        return new TaskRegistration<>("greet", 1, null, Greet.Input.class, Greet.Output.class, new Greet());
    }
}
