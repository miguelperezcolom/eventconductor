package ${package};

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskHandler;
import jakarta.enterprise.context.ApplicationScoped;

/** An example task: greets the process variable {@code name}. Registered for its step in {@link Tasks}. */
@ApplicationScoped
public class ${handler} implements TaskHandler<${handler}.In, ${handler}.Out> {

    public record In(String name) {}         // bound from the process variables by name
    public record Out(String greeting) {}    // merged back into the process

    @Override
    public Out handle(In in, TaskContext ctx) {
        return new Out("Hola, " + in.name());
    }
}
