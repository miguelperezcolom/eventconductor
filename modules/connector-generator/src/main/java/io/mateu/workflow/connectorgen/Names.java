package io.mateu.workflow.connectorgen;

import io.mateu.workflow.analysis.ConnectorRules;

import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;

/** The names a connector needs, made from an OpenAPI document's: ids, operation names, inputs, outputs. */
final class Names {

    /** Words JEXL reads as operators or literals: such a property is read as {@code body['size']}, not {@code body.size}. */
    private static final Set<String> JEXL_RESERVED = Set.of("and", "or", "not", "eq", "ne", "lt", "gt", "le", "ge",
            "div", "mod", "size", "empty", "new", "var", "let", "const", "return", "if", "else", "for", "while", "do",
            "continue", "break", "function", "true", "false", "null", "NaN", "switch", "case", "default", "try", "catch",
            "finally", "throw", "instanceof");

    private static final int MAX = 100;

    /** A connector id from a title: {@code "Swagger Petstore"} → {@code swagger-petstore}; empty when nothing is left. */
    static String connectorId(String title) {
        if (title == null) {
            return "";
        }
        var id = title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]+", "-").replaceAll("-{2,}", "-")
                .replaceAll("^[^a-z0-9]+", "").replaceAll("[-_.]+$", "");
        return truncate(id);
    }

    /** An operation name from an operationId, keeping it as written where the connector rules allow. */
    static String operationName(String operationId) {
        if (operationId == null) {
            return "";
        }
        var name = operationId.trim().replaceAll("[^A-Za-z0-9_.-]+", "_").replaceAll("^[^A-Za-z0-9]+", "");
        return truncate(name);
    }

    /**
     * An operation name for an operation without an operationId, from its method and path:
     * {@code GET /pets/{petId}/photos} → {@code getPetsByPetIdPhotos}.
     */
    static String fallbackOperationName(String method, String path) {
        var name = new StringBuilder(method.toLowerCase(Locale.ROOT));
        for (var segment : path.split("/")) {
            if (segment.isBlank()) {
                continue;
            }
            if (segment.startsWith("{") && segment.endsWith("}")) {
                name.append("By").append(pascal(segment.substring(1, segment.length() - 1)));
            } else {
                name.append(pascal(segment));
            }
        }
        return truncate(name.toString());
    }

    /** An identifier ({@code [A-Za-z_][A-Za-z0-9_]*}) for a parameter or a property: {@code X-Request-Id} → {@code xRequestId}. */
    static String identifier(String raw) {
        if (raw == null || raw.isBlank()) {
            return "value";
        }
        if (ConnectorRules.INPUT_NAME.matcher(raw).matches()) {
            return raw;
        }
        var words = words(raw);
        if (words.isEmpty()) {
            return "value";
        }
        var name = new StringBuilder(words.getFirst().toLowerCase(Locale.ROOT));
        words.stream().skip(1).forEach(word -> name.append(capitalize(word)));
        var result = Character.isDigit(name.charAt(0)) ? "_" + name : name.toString();
        return truncate(result);
    }

    /**
     * An {@link #identifier} an expression can name: a word of the expression language is not one ({@code ${size}} does
     * not parse), so {@code size} is {@code sizeValue}.
     */
    static String inputName(String raw) {
        var name = identifier(raw);
        return JEXL_RESERVED.contains(name) ? name + "Value" : name;
    }

    /** {@code pet-store_items} → {@code PetStoreItems}. */
    static String pascal(String raw) {
        var name = new StringBuilder();
        words(raw).forEach(word -> name.append(capitalize(word)));
        return name.toString();
    }

    /** The JEXL that reads {@code property} of {@code root}: {@code body.id}, or {@code body['x-rate']}. */
    static String member(String root, String property) {
        if (property.matches("[A-Za-z_][A-Za-z0-9_]*") && !JEXL_RESERVED.contains(property)) {
            return root + "." + property;
        }
        return root + "['" + property.replace("\\", "\\\\").replace("'", "\\'") + "']";
    }

    /** {@code name}, or {@code name_2}, {@code name_3}… — the first not in {@code taken} (which it joins). */
    static String unique(String name, Set<String> taken) {
        var candidate = name;
        for (int i = 2; taken.contains(candidate); i++) {
            var suffix = "_" + i;
            candidate = truncate(name, MAX - suffix.length()) + suffix;
        }
        taken.add(candidate);
        return candidate;
    }

    private static java.util.List<String> words(String raw) {
        var words = new ArrayList<String>();
        for (var part : raw.split("[^A-Za-z0-9]+")) {
            if (!part.isEmpty()) {
                words.add(part);
            }
        }
        return words;
    }

    private static String capitalize(String word) {
        return word.isEmpty() ? word : Character.toUpperCase(word.charAt(0)) + word.substring(1);
    }

    private static String truncate(String name) {
        return truncate(name, MAX);
    }

    private static String truncate(String name, int max) {
        return name.length() <= max ? name : name.substring(0, max);
    }

    private Names() {
    }
}
