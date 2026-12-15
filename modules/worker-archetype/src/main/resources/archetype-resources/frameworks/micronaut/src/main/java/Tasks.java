package ${package};

import io.mateu.workflow.worker.api.TaskRegistration;
import io.micronaut.context.annotation.Factory;
import jakarta.inject.Singleton;

/** The tasks this worker serves: one TaskRegistration bean per ACTION step (its id, its version, its topic). */
@Factory
public class Tasks {

    @Singleton
    TaskRegistration<SayHello.In, SayHello.Out> sayHelloTask(SayHello handler) {
        return new TaskRegistration<>("say-hello", 1, "${topic}", SayHello.In.class, SayHello.Out.class, handler);
    }
}
