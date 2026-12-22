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
    TaskRegistration<${handler}.In, ${handler}.Out> ${handler.substring(0,1).toLowerCase()}${handler.substring(1)}Task(${handler} handler) {
        return new TaskRegistration<>("${stepId}", ${stepVersion}, "${topic}", ${handler}.In.class, ${handler}.Out.class, handler);
    }
}
