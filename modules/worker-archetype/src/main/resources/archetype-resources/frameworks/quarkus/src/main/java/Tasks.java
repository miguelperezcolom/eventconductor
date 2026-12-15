package ${package};

import io.mateu.workflow.worker.api.TaskRegistration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;

/** The tasks this worker serves: one TaskRegistration bean per ACTION step (its id, its version, its topic). */
@ApplicationScoped
public class Tasks {

    @Produces
    @Singleton
    TaskRegistration<SayHello.In, SayHello.Out> sayHelloTask(SayHello handler) {
        return new TaskRegistration<>("say-hello", 1, "${topic}", SayHello.In.class, SayHello.Out.class, handler);
    }
}
