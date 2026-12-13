package io.mateu.workflow.application.usecases.export;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A test-kit scenario as a document — the format {@code workflow-test} reads ({@code Scenario}, {@code @ScenarioSource};
 * see the testing guide, "Scenarios as data") — and how it is written: YAML with a header of {@code #} comments, or
 * JSON. The one writer of that format, shared by the local runner's {@code --save-scenario} and by the export of a
 * real process ({@link ExportProcessScenario}), so both write the same keys in the same order.
 */
public final class ScenarioDocument {

    /** The keys of a scenario, in the order they are written; anything else follows them. */
    static final List<String> ORDER = List.of("name", "description", "workflow", "businessKey", "variables",
            "tasks", "steps", "http", "llm", "agents", "then", "expect");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final YAMLMapper YAML = new YAMLMapper();

    private final Map<String, Object> body;
    private final List<String> comments = new ArrayList<>();

    /** A scenario with these keys (copied; written in {@link #ORDER}). */
    public ScenarioDocument(Map<String, ?> body) {
        this.body = ordered(body);
    }

    /** Adds a line to the header (YAML comments; folded into {@code description} in JSON, which has none). */
    public ScenarioDocument comment(String line) {
        if (line != null) {
            line.lines().forEach(comments::add);
        }
        return this;
    }

    /** The header lines, without their {@code #}. */
    public List<String> comments() {
        return List.copyOf(comments);
    }

    /** The scenario's keys, in the order they are written. */
    public Map<String, Object> body() {
        return body;
    }

    /** The scenario as YAML, its header first. */
    public String toYaml() {
        var header = new StringBuilder();
        comments.forEach(line -> header.append(line.isEmpty() ? "#" : "# " + line).append('\n'));
        try {
            return header + YAML.writeValueAsString(body).replaceFirst("^---\\s*\\n", "");
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The scenario as JSON (pretty); the header becomes the end of its {@code description}. */
    public String toJson() {
        var json = new LinkedHashMap<>(body);
        if (!comments.isEmpty()) {
            var description = json.get("description") instanceof String text && !text.isBlank() ? text + "\n" : "";
            json.put("description", description + String.join("\n", comments));
            json = ordered(json);
        }
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(json);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static LinkedHashMap<String, Object> ordered(Map<String, ?> keys) {
        var ordered = new LinkedHashMap<String, Object>();
        for (var key : ORDER) {
            if (keys.containsKey(key)) {
                ordered.put(key, keys.get(key));
            }
        }
        keys.forEach((key, value) -> {
            if (!ordered.containsKey(key)) {
                ordered.put(key, value);
            }
        });
        return ordered;
    }
}
