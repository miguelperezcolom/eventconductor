package ${package};

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The tasks this worker serves: one TaskRegistration bean per ACTION step (its id, its version, its topic). */
@Configuration
public class Tasks {

    @Bean
    TaskRegistration<${handler}.In, ${handler}.Out> ${handler.substring(0,1).toLowerCase()}${handler.substring(1)}Task(${handler} handler) {
        return new TaskRegistration<>("${stepId}", ${stepVersion}, "${topic}", ${handler}.In.class, ${handler}.Out.class, handler);
    }
}
