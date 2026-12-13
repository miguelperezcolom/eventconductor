package io.mateu.workflow.runner;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** JSON and YAML as a run reads and prints them. */
final class Json {

    static final ObjectMapper JSON = new ObjectMapper();
    static final YAMLMapper YAML = new YAMLMapper();

    private Json() {
    }

    /** A JSON or YAML file holding an object, as JSON text. */
    static String readObject(Path file) {
        try {
            var text = Files.readString(file);
            var name = file.getFileName().toString().toLowerCase();
            JsonNode node = name.endsWith(".json") ? JSON.readTree(text) : YAML.readTree(text);
            if (node == null || !node.isObject()) {
                throw new RunOptions.InvalidArguments(file + " does not hold an object of variables");
            }
            return JSON.writeValueAsString(node);
        } catch (IOException e) {
            throw new RunOptions.InvalidArguments("Cannot read " + file + ": " + e.getMessage());
        }
    }

    /** A JSON object as a map, its values as plain Java values (maps, lists, numbers, text, booleans). */
    static Map<String, Object> object(String json, String what) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            var node = JSON.readTree(json);
            if (!node.isObject()) {
                throw new RunOptions.InvalidArguments(what + " must be a JSON object, not " + json);
            }
            return JSON.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (IOException e) {
            throw new RunOptions.InvalidArguments(what + " is not JSON: " + e.getMessage());
        }
    }

    /** A value as typed on the console: JSON when it reads as JSON ({@code 12}, {@code true}, {@code [..]}), else text. */
    static Object typed(String text) {
        var trimmed = text.strip();
        try {
            var node = JSON.readTree(trimmed);
            if (node != null && !node.isMissingNode() && (!node.isTextual() || trimmed.startsWith("\""))) {
                return JSON.convertValue(node, Object.class);
            }
        } catch (IOException notJson) {
            // text
        }
        return trimmed;
    }

    /** A value as the engine holds it (text), shown as what it is: JSON when it is JSON, else the text. */
    static Object typedText(String value) {
        return value == null ? null : typed(value);
    }

    /** Text the engine holds (a variable value, an output) shown on one line, cut at {@code max} characters. */
    static String brief(String text, int max) {
        if (text == null) {
            return "";
        }
        var oneLine = text.replaceAll("\\s*\\R\\s*", " ").strip();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max - 1) + "…";
    }

    static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
