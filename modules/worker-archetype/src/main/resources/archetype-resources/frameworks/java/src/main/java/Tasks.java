package ${package};

import io.mateu.workflow.worker.api.TaskRegistration;

import java.util.List;

/** The tasks this worker serves: one TaskRegistration per ACTION step (its id, its version, its topic). */
public final class Tasks {

    private Tasks() {
    }

    static List<TaskRegistration<?, ?>> all() {
        return List.of(
                new TaskRegistration<>("${stepId}", ${stepVersion}, "${topic}", ${handler}.In.class, ${handler}.Out.class,
                        new ${handler}()));
    }
}
