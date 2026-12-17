package io.mateu.workflow.security.signing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.TreeMap;

/**
 * A digest of an object's content that both ends of a wire compute the same way, whatever the JSON library did to
 * field order: the object as a JSON tree, keys sorted, and null, false, empty strings, empty arrays and empty
 * objects left out — so a field one side omits and the other writes as its empty default hashes the same.
 * SHA-256, base64url.
 *
 * <p>It binds a signature to what a message says, not to its bytes: the consumer only has the message as it was
 * read. A producer and a consumer whose versions disagree on a field's non-empty value will not match, and the
 * message is refused as tampered — the safe answer.
 */
public final class CanonicalDigest {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private CanonicalDigest() {
    }

    public static String of(Object value) {
        try {
            var canonical = canonical(value instanceof JsonNode node ? node : JSON.valueToTree(value));
            var bytes = JSON.writeValueAsString(canonical == null ? JSON.nullNode() : canonical)
                    .getBytes(StandardCharsets.UTF_8);
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot digest a " + (value == null ? "null" : value.getClass().getSimpleName()), e);
        }
    }

    private static JsonNode canonical(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        if (node.isBoolean() && !node.booleanValue()) return null;
        if (node.isTextual() && node.textValue().isEmpty()) return null;
        if (node.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            node.properties().forEach(e -> {
                var value = canonical(e.getValue());
                if (value != null) sorted.put(e.getKey(), value);
            });
            if (sorted.isEmpty()) return null;
            ObjectNode out = JSON.createObjectNode();
            sorted.forEach(out::set);
            return out;
        }
        if (node.isArray()) {
            if (node.isEmpty()) return null;
            ArrayNode out = JSON.createArrayNode();
            node.forEach(item -> {
                var value = canonical(item);
                out.add(value == null ? JSON.nullNode() : value);
            });
            return out;
        }
        return node;
    }
}
