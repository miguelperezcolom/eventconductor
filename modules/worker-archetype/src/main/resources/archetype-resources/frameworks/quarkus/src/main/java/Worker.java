package ${package};

import io.mateu.workflow.worker.remote.RemoteWorker;
import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import jakarta.inject.Inject;

/**
 * The worker: asks the engine for the tasks of its topics until Quarkus is stopped, and runs them with the
 * TaskRegistration beans ({@link Tasks}).
 */
@QuarkusMain
public class Worker implements QuarkusApplication {

    @Inject
    RemoteWorker worker;

    public static void main(String... args) {
        Quarkus.run(Worker.class, args);
    }

    @Override
    public int run(String... args) {
        worker.start();
        Quarkus.waitForExit();
        worker.stop();
        return 0;
    }
}
