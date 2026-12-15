package ${package};

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The tasks this worker serves: one TaskRegistration bean per ACTION step (its id, its version, its topic). */
@Configuration
public class Tasks {

    @Bean
    TaskRegistration<SayHello.In, SayHello.Out> sayHelloTask(SayHello handler) {
        return new TaskRegistration<>("say-hello", 1, "${topic}", SayHello.In.class, SayHello.Out.class, handler);
    }
}
