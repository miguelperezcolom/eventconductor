package io.mateu.workflow.chaos.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The campaign's Java remote worker: plays back the TEST_CONFIG scenario a process carries, exactly as the Python
 * worker and the Kafka test worker do, over whichever worker-remote delivery it is started with (long-poll, SSE or
 * gRPC: eventconductor.worker.remote.*), so the same step behaves the same whatever transport serves it.
 */
@SpringBootApplication
public class ChaosJavaWorker {

    public static void main(String[] args) {
        SpringApplication.run(ChaosJavaWorker.class, args);
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    @Bean
    TaskRegistry chaosTasks(@Value("${chaos.topics:hwork}") List<String> topics,
                            @Value("${chaos.definitions:/defs}") String definitions,
                                           @Value("${chaos.engine-api:http://engine1:8080/workflow/api}") String api,
                                           @Value("${chaos.engine-headers:X-Api-Key=chaos}") String headers) {
        var engine = new EngineAttempts(api, headers);
        var out = new ArrayList<TaskRegistration<?, ?>>();
        // The worker API resolves a handler by step id (an ACTION without task:), not by topic: one registration
        // per step of the served topics, read from the campaign's definitions.
        for (var step : stepsOn(definitions, topics).entrySet()) {
            out.add(registration(step.getKey(), step.getValue(), engine));
        }
        return new TaskRegistry(out);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static TaskRegistration<?, ?> registration(String stepId, String topic, EngineAttempts engine) {
        Class<Map<String, Object>> map = (Class) Map.class;
        return new TaskRegistration<>(stepId, 1, topic, map, map,
                (Map<String, Object> input, TaskContext context) -> play(input, context, engine));
    }

    /** stepId → topic for every ACTION step on one of {@code topics} in the definitions folder. */
    @SuppressWarnings("unchecked")
    static Map<String, String> stepsOn(String folder, List<String> topics) {
        var found = new java.util.TreeMap<String, String>();
        try (var files = java.nio.file.Files.list(java.nio.file.Path.of(folder))) {
            for (var file : files.filter(f -> f.toString().endsWith(".ec.yaml")).toList()) {
                Map<String, Object> doc = new org.yaml.snakeyaml.Yaml().load(java.nio.file.Files.readString(file));
                for (var step : (List<Map<String, Object>>) doc.getOrDefault("steps", List.of())) {
                    var topic = String.valueOf(step.get("topic"));
                    if ("ACTION".equals(step.get("type")) && topics.contains(topic)) {
                        found.put(String.valueOf(step.get("id")), topic);
                    }
                }
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("cannot read the definitions in " + folder, e);
        }
        return found;
    }

    static Map<String, Object> play(Map<String, Object> input, TaskContext context, EngineAttempts engine) {
        JsonNode config;
        try {
            var raw = input.get("TEST_CONFIG");
            config = raw == null ? JSON.createObjectNode() : JSON.readTree(String.valueOf(raw));
        } catch (Exception e) {
            throw new TaskFailure("BAD_TEST_CONFIG", e.getMessage(), false);
        }
        var spec = new LinkedHashMap<String, JsonNode>();
        config.path("default").properties().forEach(e -> spec.put(e.getKey(), e.getValue()));
        config.path("tasks").path(context.stepId()).properties().forEach(e -> spec.put(e.getKey(), e.getValue()));
        if (spec.containsKey("durationMs")) {
            sleep(spec.get("durationMs").asLong());
        }
        if ("tick".equals(context.stepId())) {
            var count = input.get("count");
            return Map.of("count", (count == null || String.valueOf(count).isBlank() ? 0
                    : Integer.parseInt(String.valueOf(count))) + 1);
        }
        var failures = spec.containsKey("failuresBeforeSuccess") ? spec.get("failuresBeforeSuccess").asInt() : 0;
        if (failures > 0) {
            // TaskContext carries no attempt number (the Python SDK's Task.attempt has it): ask the engine.
            var attempt = engine.attempt(context.processId(), context.taskExecutionId());
            if (attempt <= failures) {
                throw new TaskFailure("CHAOS_FLAKY", "failing attempt " + attempt + " of " + failures, true);
            }
        }
        if (spec.containsKey("outcome") && "ERROR".equals(spec.get("outcome").asText())) {
            throw new TaskFailure("CHAOS_ERROR", spec.containsKey("reason") ? spec.get("reason").asText()
                    : "told to fail", true);
        }
        var result = new LinkedHashMap<String, Object>();
        if (spec.containsKey("variables")) {
            for (var v : spec.get("variables")) {
                result.put(v.path("name").asText(), v.path("value").asText());
            }
        }
        return result;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TaskFailure("INTERRUPTED", "worker stopping", true);
        }
    }

    /** The attempt a task execution is on (1-based), read from the engine's step list. */
    static final class EngineAttempts {
        private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        private final String api;
        private final Map<String, String> headers = new LinkedHashMap<>();

        EngineAttempts(String api, String headers) {
            this.api = api;
            for (var pair : headers.split(";")) {
                var i = pair.indexOf('=');
                if (i > 0) this.headers.put(pair.substring(0, i).trim(), pair.substring(i + 1).trim());
            }
        }

        int attempt(String processId, String executionId) {
            try {
                var request = HttpRequest.newBuilder(URI.create(api + "/processes/" + processId + "/steps"))
                        .timeout(Duration.ofSeconds(10)).GET();
                headers.forEach(request::header);
                var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new IllegalStateException("HTTP " + response.statusCode());
                }
                for (var step : JSON.readTree(response.body())) {
                    if (executionId.equals(step.path("id").asText())) {
                        return step.path("attemptCount").asInt() + 1;
                    }
                }
                throw new IllegalStateException("execution " + executionId + " not listed");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TaskFailure("INTERRUPTED", "worker stopping", true);
            } catch (Exception e) {
                // Not knowing the attempt must not decide the outcome: retry the task later.
                throw new TaskFailure("CHAOS_ATTEMPT_UNKNOWN", String.valueOf(e), true);
            }
        }
    }
}
