package ${package};

import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.remote.RemoteWorker;
import io.mateu.workflow.worker.remote.RemoteWorkers;
import io.micronaut.context.annotation.Context;
import io.micronaut.context.env.Environment;
import io.micronaut.core.naming.conventions.StringConvention;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.util.List;

/**
 * Asks the engine for the tasks of its topics, from startup to shutdown, and runs them with the
 * TaskRegistration beans. Its settings: eventconductor.worker.remote.* (application.properties).
 */
@Context
public class RemoteWorkerService {

    private final RemoteWorker worker;

    RemoteWorkerService(Environment environment, List<TaskRegistration<?, ?>> registrations) {
        this.worker = RemoteWorkers.builder()
                .config(environment.getProperties("eventconductor.worker.remote", StringConvention.RAW))
                .strict(environment.getProperty("eventconductor.worker.strict", Boolean.class, false))
                .registrations(registrations)
                .build();
    }

    @PostConstruct
    void start() {
        worker.start();
    }

    @PreDestroy
    void stop() {
        worker.stop();
    }
}
