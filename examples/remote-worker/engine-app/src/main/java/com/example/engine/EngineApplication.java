package com.example.engine;

import com.example.greetings.GreetingTasks;
import io.mateu.workflow.autoconfigure.WorkflowEmbeddedApplication;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Import;

/** The engine, embedded, serving the greeting tasks in its own JVM (worker-embedded). */
@WorkflowEmbeddedApplication
@Import(GreetingTasks.class)
public class EngineApplication {

    public static void main(String[] args) {
        SpringApplication.run(EngineApplication.class, args);
    }
}
