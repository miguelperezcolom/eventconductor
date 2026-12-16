package ${package};

import io.micronaut.context.ApplicationContext;
import io.micronaut.runtime.Micronaut;

/** The worker: Micronaut starts {@link RemoteWorkerService}, which serves the TaskRegistration beans ({@link Tasks}). */
public class Worker {

    public static void main(String[] args) {
        ApplicationContext context = Micronaut.run(Worker.class, args);
        // With no HTTP server Micronaut runs as a CLI application and registers no shutdown hook: close the context
        // on Ctrl+C / SIGTERM, so the worker stops asking for tasks and lets the running ones finish.
        Runtime.getRuntime().addShutdownHook(new Thread(context::close, "worker-shutdown"));
    }
}
