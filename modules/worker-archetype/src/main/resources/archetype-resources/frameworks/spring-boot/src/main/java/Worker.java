package ${package};

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * The worker: with eventconductor.worker.remote.url set (application.properties), worker-remote asks the engine
 * for the tasks of its topics and runs them with the TaskRegistration beans ({@link Tasks}).
 */
@SpringBootApplication
public class Worker {

    public static void main(String[] args) {
        SpringApplication.run(Worker.class, args);
    }
}
