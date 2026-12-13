package com.example;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskHandler;

public class Greet implements TaskHandler<Greet.Input, Greet.Output> {

    /** The process variables the step reads. */
    public record Input(String name) {}

    /** The variables it writes back into the process. */
    public record Output(String greeting) {}

    @Override
    public Output handle(Input input, TaskContext context) {
        String name = input.name() != null ? input.name() : "World";
        System.out.println("Hello, " + name + "!");
        return new Output("Hello, " + name + "!");
    }
}
