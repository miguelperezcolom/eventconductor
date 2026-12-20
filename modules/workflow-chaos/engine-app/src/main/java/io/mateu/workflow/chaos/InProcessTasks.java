package io.mateu.workflow.chaos;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/**
 * A Java task handler served in-process by worker-embedded (step {@code e} of c-linear, topic {@code ework}): the embedded transport, beside
 * the remote ones (long-poll, SSE, gRPC) and Kafka. It stamps the variable {@code servedBy=embedded} so the
 * reconciler can see the step ran here.
 */
@Configuration
class InProcessTasks {

    @Bean
    @SuppressWarnings({"unchecked", "rawtypes"})
    TaskRegistration<Map<String, Object>, Map<String, Object>> embeddedChaosTask() {
        Class<Map<String, Object>> map = (Class) Map.class;
        return new TaskRegistration<>("e", 1, "ework", map, map,
                (input, context) -> Map.of("servedBy", "embedded"));
    }
}
