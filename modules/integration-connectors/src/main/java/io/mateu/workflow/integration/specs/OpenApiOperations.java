package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One operation of an OpenAPI 3.x document reduced to what an endpoint serving it needs at run time — its method
 * and path, its parameters, its request body, its success response and its security — so the engine does not read
 * the document again once the definition is imported. Local {@code $ref}s of parameters, bodies and responses are
 * followed; schemas keep theirs, and the document's {@code components.schemas} travel along for them.
 */
public final class OpenApiOperations {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> METHODS = List.of("get", "put", "post", "delete", "options", "head", "patch", "trace");
    private static final Set<String> HTTP_SCHEMES = Set.of("basic", "bearer");

    private OpenApiOperations() {
    }

    /** The operation's contract (see the class comment); throws when the document has no such operation. */
    public static Map<String, Object> contract(JsonNode document, String operationId, String where) {
        if (document == null || !document.path("openapi").asText("").startsWith("3.")) {
            throw new IllegalStateException(where + ": the document is not an OpenAPI 3.x document.");
        }
        var paths = document.path("paths");
        for (var entry : paths.properties()) {
            var item = OpenApiStepResolver.resolve(document, entry.getValue());
            for (var method : METHODS) {
                var op = item.path(method);
                if (op.isObject() && operationId.equals(op.path("operationId").asText(null))) {
                    return contract(document, entry.getKey(), method, item, op, where + ": operation '" + operationId + "'");
                }
            }
        }
        throw new IllegalStateException(where + ": the document has no operation '" + operationId + "'.");
    }

    private static Map<String, Object> contract(JsonNode doc, String path, String method, JsonNode item, JsonNode op,
                                                String where) {
        var result = new LinkedHashMap<String, Object>();
        result.put("method", method.toUpperCase());
        result.put("path", path);
        result.put("version", doc.path("openapi").asText());
        var byKey = new LinkedHashMap<String, Map<String, Object>>();
        for (var source : List.of(item.path("parameters"), op.path("parameters"))) {
            for (var node : source) {
                var parameter = OpenApiStepResolver.resolve(doc, node);
                var in = parameter.path("in").asText("");
                var name = parameter.path("name").asText("");
                if (name.isEmpty() || !Set.of("path", "query", "header", "cookie").contains(in)) continue;
                var p = new LinkedHashMap<String, Object>();
                p.put("name", name);
                p.put("in", in);
                p.put("required", "path".equals(in) || parameter.path("required").asBoolean(false));
                var schema = parameter.has("schema") ? parameter.get("schema")
                        : parameter.path("content").properties().stream().findFirst().map(e -> e.getValue().path("schema")).orElse(null);
                if (schema != null && !schema.isMissingNode()) p.put("schema", JSON.convertValue(schema, Object.class));
                byKey.put(in + ":" + (("header".equals(in)) ? name.toLowerCase() : name), p);
            }
        }
        result.put("parameters", new ArrayList<>(byKey.values()));
        var body = OpenApiStepResolver.resolve(doc, op.path("requestBody"));
        if (body.has("content")) {
            var request = new LinkedHashMap<String, Object>();
            request.put("required", body.path("required").asBoolean(false));
            var types = new ArrayList<String>();
            body.path("content").fieldNames().forEachRemaining(types::add);
            request.put("contentTypes", types);
            var json = types.stream().filter(OpenApiOperations::isJson).findFirst().orElse(null);
            if (json != null && body.path("content").path(json).has("schema")) {
                request.put("schema", JSON.convertValue(body.path("content").path(json).path("schema"), Object.class));
            }
            result.put("requestBody", request);
        }
        var responses = op.path("responses");
        var codes = new ArrayList<String>();
        responses.fieldNames().forEachRemaining(codes::add);
        codes.stream().filter(c -> c.matches("2(\\d\\d|XX)")).sorted().findFirst().ifPresent(code -> {
            var response = new LinkedHashMap<String, Object>();
            response.put("status", code.endsWith("XX") ? 200 : Integer.parseInt(code));
            var content = OpenApiStepResolver.resolve(doc, responses.get(code)).path("content");
            content.properties().stream().filter(e -> isJson(e.getKey())).findFirst().ifPresent(e -> {
                if (e.getValue().has("schema")) response.put("schema", JSON.convertValue(e.getValue().get("schema"), Object.class));
            });
            result.put("response", response);
        });
        // Security: the operation's, else the document's; absent means none was declared at all.
        var security = op.has("security") ? op.get("security") : doc.get("security");
        if (security != null) {
            var requirements = new ArrayList<Map<String, Object>>();
            var schemes = new LinkedHashMap<String, Object>();
            for (var requirement : security) {
                var r = new LinkedHashMap<String, Object>();
                for (var scheme : requirement.properties()) {
                    var definition = OpenApiStepResolver.resolve(doc, doc.path("components").path("securitySchemes").path(scheme.getKey()));
                    if (definition.isMissingNode() || definition.isEmpty()) {
                        throw new IllegalStateException(where + " requires security scheme '" + scheme.getKey()
                                + "', which the document does not define.");
                    }
                    schemes.put(scheme.getKey(), scheme(definition, scheme.getKey(), where));
                    r.put(scheme.getKey(), JSON.convertValue(scheme.getValue(), List.class));
                }
                requirements.add(r);
            }
            result.put("security", requirements);
            result.put("securitySchemes", schemes);
        }
        var schemas = doc.path("components").path("schemas");
        if (schemas.isObject() && !schemas.isEmpty()) {
            result.put("components", Map.of("schemas", JSON.convertValue(schemas, Object.class)));
        }
        return result;
    }

    /** A security scheme the endpoint can enforce, reduced to what enforcing it needs. */
    private static Map<String, Object> scheme(JsonNode definition, String name, String where) {
        var type = definition.path("type").asText("");
        var scheme = new LinkedHashMap<String, Object>();
        scheme.put("type", type);
        switch (type) {
            case "apiKey" -> {
                var in = definition.path("in").asText("");
                if (!Set.of("header", "query", "cookie").contains(in) || definition.path("name").asText("").isBlank()) {
                    throw new IllegalStateException(where + ": API key scheme '" + name + "' needs in (header, query or cookie) and name.");
                }
                scheme.put("in", in);
                scheme.put("name", definition.path("name").asText());
            }
            case "http" -> {
                var http = definition.path("scheme").asText("").toLowerCase();
                if (!HTTP_SCHEMES.contains(http)) {
                    throw new IllegalStateException(where + ": HTTP scheme '" + name + "' is '" + http
                            + "'; the engine serves basic and bearer.");
                }
                scheme.put("scheme", http);
            }
            case "oauth2", "openIdConnect" -> {
            }
            default -> throw new IllegalStateException(where + ": security scheme '" + name + "' of type '" + type
                    + "' cannot be enforced by the engine (it serves apiKey, http basic/bearer, oauth2 and openIdConnect).");
        }
        return scheme;
    }

    static boolean isJson(String mediaType) {
        var type = mediaType.toLowerCase();
        return type.equals("application/json") || type.matches("application/[\\w.+-]*\\+json") || type.startsWith("application/json;");
    }
}
