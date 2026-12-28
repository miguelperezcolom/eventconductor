package io.mateu.workflow.connectorgen;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.analysis.ConnectorRules;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns an OpenAPI 3.x document into an {@code .ecconnector}: a starting point the author edits, not a build
 * artefact — the file is the source of truth once written.
 *
 * <ul>
 *   <li><b>Operations</b>: one per operation the filters keep, named by its {@code operationId} (or, without
 *       one, by method and path: {@code GET /pets/{petId}} → {@code getPetsByPetId}); {@code summary} is the
 *       title. Deprecated operations are left out unless asked for.</li>
 *   <li><b>Inputs</b>: path, query and header parameters, and the request body's top-level properties (a body
 *       that is not an object with properties is one input, {@code body}). The request templates reference
 *       them; an input that is not given is left out of the request.</li>
 *   <li><b>Base URL</b>: the first server, its variables at their defaults; a relative one resolved against
 *       the document's URL.</li>
 *   <li><b>Auth</b>: the security schemes the kept operations require, as the credential types EventConductor
 *       has — {@code basic}, {@code bearer}, {@code api-key}, {@code oauth2-client-credentials},
 *       {@code oauth2-authorization-code} (an OAuth2 API also takes a {@code bearer} token got elsewhere) —
 *       and the OAuth2 scopes they need. How to create the credential (the API key's header, the token URL)
 *       is written in the file's header.</li>
 *   <li><b>Outputs</b>: the success response's top-level properties (required first, at most
 *       {@code maxOutputs}), each read from {@code body.<property>}; any other body is one output, {@code result}.</li>
 *   <li><b>Errors</b>: the documented 4xx responses as named errors ({@code 404} → {@code not_found}, {@code 429}
 *       → {@code rate_limited}, retryable).</li>
 * </ul>
 * The result passes {@link ConnectorRules} — the rules the engine and the Maven plugin load a connector with.
 */
public final class OpenApiConnectorGenerator {

    private static final List<String> METHODS = List.of("get", "put", "post", "delete", "options", "head", "patch", "trace");
    private static final Pattern PATH_PARAMETER = Pattern.compile("\\{([^}/]+)}");
    private static final Map<Integer, String> ERROR_NAMES = Map.ofEntries(
            Map.entry(400, "bad_request"), Map.entry(401, "unauthorized"), Map.entry(403, "forbidden"),
            Map.entry(404, "not_found"), Map.entry(405, "method_not_allowed"), Map.entry(409, "conflict"),
            Map.entry(410, "gone"), Map.entry(412, "precondition_failed"), Map.entry(413, "too_large"),
            Map.entry(415, "unsupported_media_type"), Map.entry(422, "validation_failed"),
            Map.entry(429, "rate_limited"));
    /** Headers the request sets itself (Content-Type, Accept) or the step's auth sets (Authorization). */
    private static final Set<String> RESERVED_HEADERS = Set.of("authorization", "content-type", "accept");
    private static final int MANY_OPERATIONS = 50;

    private static final YAMLMapper YAML = YAMLMapper.builder()
            .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
            .disable(YAMLGenerator.Feature.SPLIT_LINES)
            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES)
            .enable(YAMLGenerator.Feature.INDENT_ARRAYS_WITH_INDICATOR)
            .build();

    /** Generates the connector for a loaded document. */
    public static GeneratedConnector generate(OpenApiSpec spec, GenerationOptions options) {
        return new Run(spec, options == null ? GenerationOptions.defaults() : options).generate();
    }

    /** One generation: its notes and credential hints accumulate here. */
    private static final class Run {

        private final OpenApiSpec spec;
        private final GenerationOptions options;
        private final List<String> notes = new ArrayList<>();
        private final List<String> credentialHints = new ArrayList<>();
        private final OpenApiDocument document;

        Run(OpenApiSpec spec, GenerationOptions options) {
            this.spec = spec;
            this.options = options;
            this.document = new OpenApiDocument(spec.document(), this::note);
        }

        private void note(String note) {
            if (!notes.contains(note)) {
                notes.add(note);
            }
        }

        GeneratedConnector generate() {
            var root = spec.document();
            if (root == null || !root.isObject()) {
                throw new GenerationException(spec.source() + " is not an OpenAPI document (a map with openapi, info and paths).");
            }
            if (root.has("swagger")) {
                throw new GenerationException(spec.source() + " is Swagger " + root.path("swagger").asText()
                        + ": convert it to OpenAPI 3 first (for example with swagger2openapi, or the converter at"
                        + " converter.swagger.io).");
            }
            var openapi = root.path("openapi").asText("");
            if (!openapi.startsWith("3.")) {
                throw new GenerationException(spec.source() + " is not an OpenAPI 3.x document (openapi: '" + openapi + "').");
            }
            var info = root.path("info");
            var id = options.id() != null && !options.id().isBlank() ? options.id().trim()
                    : Names.connectorId(info.path("title").asText(null));
            if (!ConnectorRules.CONNECTOR_ID.matcher(id).matches()) {
                throw new GenerationException(id.isEmpty()
                        ? "The document has no title to take the connector id from: give one (id)."
                        : "The connector id '" + id + "' must be lower-case letters, digits, '.', '_' or '-'.");
            }
            var connector = new LinkedHashMap<String, Object>();
            connector.put("id", id);
            connector.put("version", options.version());
            var title = options.title() != null && !options.title().isBlank() ? options.title().trim()
                    : line(info.path("title").asText(null), 120);
            putIfPresent(connector, "title", title);
            putIfPresent(connector, "description",
                    paragraph(info.path("summary").asText(info.path("description").asText(null)), 300));
            var docs = root.path("externalDocs").path("url").asText(null);
            if (docs != null && docs.matches("(?i)https?://\\S+")) {
                connector.put("docs", docs);
            }
            connector.put("baseUrl", baseUrl(root));

            var selected = select(candidates(root));
            var operations = new LinkedHashMap<String, Object>();
            var requirements = new LinkedHashMap<String, Set<String>>();
            for (var candidate : selected) {
                var operation = operation(candidate);
                if (operation == null) {
                    continue;
                }
                operations.put(candidate.name(), operation);
                security(root, candidate.operation()).forEach((scheme, scopes) ->
                        requirements.computeIfAbsent(scheme, s -> new TreeSet<>()).addAll(scopes));
            }
            if (operations.isEmpty()) {
                throw new GenerationException("No operation of " + spec.source() + " could be generated: "
                        + String.join(" ", notes));
            }
            var auth = auth(root, requirements);
            if (auth != null) {
                connector.put("auth", auth);
            }
            connector.put("operations", operations);
            if (operations.size() > MANY_OPERATIONS) {
                note(operations.size() + " operations were generated: keep the ones the processes use (operations,"
                        + " tags or paths), a connector is easier to read and to version small.");
            }

            var problems = ConnectorRules.documentProblems(connector, "the generated connector");
            if (!problems.isEmpty()) {
                throw new GenerationException("The connector generated from " + spec.source()
                        + " does not pass the connector rules: " + String.join(" ", problems));
            }
            return new GeneratedConnector(id, connector, text(connector, info, openapi), List.copyOf(notes));
        }

        // ---- base URL ----

        private String baseUrl(JsonNode root) {
            if (options.baseUrl() != null && !options.baseUrl().isBlank()) {
                return checkedBaseUrl(stripSlash(options.baseUrl().trim()), "baseUrl");
            }
            var servers = root.path("servers");
            if (!servers.isArray() || servers.isEmpty()) {
                if (spec.location() != null) {
                    // OpenAPI: no servers means "/", relative to where the document is.
                    var origin = spec.location().resolve("/").toString();
                    note("The document lists no servers: the base URL is where it was fetched from (" + origin + ").");
                    return checkedBaseUrl(stripSlash(origin), "the document's location");
                }
                throw new GenerationException(spec.source() + " lists no servers: give the API's base URL (baseUrl).");
            }
            var server = servers.get(0);
            var url = server.path("url").asText("");
            Matcher variable = Pattern.compile("\\{([^}]+)}").matcher(url);
            var expanded = new StringBuilder();
            while (variable.find()) {
                var value = server.path("variables").path(variable.group(1)).path("default").asText(null);
                if (value == null) {
                    throw new GenerationException("The server URL '" + url + "' has the variable {" + variable.group(1)
                            + "} with no default: give the base URL (baseUrl).");
                }
                variable.appendReplacement(expanded, Matcher.quoteReplacement(value));
            }
            variable.appendTail(expanded);
            url = expanded.toString();
            if (!url.matches("(?i)https?://.*")) {
                if (spec.location() == null) {
                    throw new GenerationException("The server URL '" + url + "' is relative and the document is a"
                            + " file: give the API's base URL (baseUrl).");
                }
                url = spec.location().resolve(url.isEmpty() ? "/" : url).toString();
            }
            for (int i = 1; i < servers.size(); i++) {
                var other = servers.get(i).path("url").asText("");
                var description = servers.get(i).path("description").asText("");
                note("The document lists another server: " + other + (description.isBlank() ? "" : " (" + line(description, 80) + ")")
                        + " — a step reaches it with a connection, or regenerate with that baseUrl.");
            }
            return checkedBaseUrl(stripSlash(url), "the server URL");
        }

        private String checkedBaseUrl(String url, String what) {
            if (!url.matches("(?i)https?://[^/\\s]+.*")) {
                throw new GenerationException(what + " '" + url + "' is not an http(s) URL.");
            }
            if (url.contains("${")) {
                throw new GenerationException(what + " '" + url + "' may not contain a template.");
            }
            if (url.regionMatches(true, 0, "http://", 0, 7)) {
                note("The base URL is plain http (" + url + "): credentials would travel unencrypted.");
            }
            return url;
        }

        // ---- choosing operations ----

        private record Candidate(String path, String method, JsonNode pathItem, JsonNode operation, String name,
                                 String operationId) {
        }

        private List<Candidate> candidates(JsonNode root) {
            var candidates = new ArrayList<Candidate>();
            var taken = new LinkedHashSet<String>();
            root.path("paths").properties().forEach(entry -> {
                var path = entry.getKey();
                var item = document.resolve(entry.getValue());
                item.properties().forEach(member -> {
                    var method = member.getKey().toLowerCase(Locale.ROOT);
                    if (!METHODS.contains(method)) {
                        return;
                    }
                    var operation = member.getValue();
                    var operationId = operation.path("operationId").asText(null);
                    var name = Names.operationName(operationId);
                    if (name.isEmpty()) {
                        name = Names.fallbackOperationName(method, path);
                    }
                    candidates.add(new Candidate(path, method, item, operation, Names.unique(name, taken), operationId));
                });
            });
            if (candidates.isEmpty()) {
                throw new GenerationException(spec.source() + " defines no operations (paths is empty).");
            }
            return candidates;
        }

        private List<Candidate> select(List<Candidate> candidates) {
            var wanted = options.operations();
            var pathPatterns = options.paths().stream().map(Run::glob).toList();
            var found = new LinkedHashSet<String>();
            var selected = new ArrayList<Candidate>();
            for (var candidate : candidates) {
                boolean named = wanted.contains(candidate.name())
                        || candidate.operationId() != null && wanted.contains(candidate.operationId());
                if (named) {
                    found.add(wanted.contains(candidate.name()) ? candidate.name() : candidate.operationId());
                }
                if (!wanted.isEmpty() && !named) {
                    continue;
                }
                if (!options.tags().isEmpty()) {
                    var tags = new LinkedHashSet<String>();
                    candidate.operation().path("tags").forEach(tag -> tags.add(tag.asText()));
                    if (tags.stream().noneMatch(options.tags()::contains)) {
                        continue;
                    }
                }
                if (!pathPatterns.isEmpty() && pathPatterns.stream().noneMatch(p -> p.matcher(candidate.path()).matches())) {
                    continue;
                }
                var method = candidate.method().toUpperCase(Locale.ROOT);
                if (!io.mateu.workflow.analysis.HttpCallRules.METHODS.contains(method)) {
                    note("Operation " + method + " " + candidate.path() + " is left out: HTTP_CALL does not send " + method + ".");
                    continue;
                }
                if (candidate.operation().path("deprecated").asBoolean(false) && !options.includeDeprecated() && !named) {
                    note("Operation '" + candidate.name() + "' is deprecated and left out (includeDeprecated keeps it).");
                    continue;
                }
                selected.add(candidate);
            }
            var missing = new ArrayList<>(wanted.stream().filter(name -> !found.contains(name)).sorted().toList());
            if (!missing.isEmpty()) {
                throw new GenerationException("No operation " + missing + " in " + spec.source() + ". It has: "
                        + summary(candidates.stream().map(Candidate::name).toList()) + ".");
            }
            if (selected.isEmpty()) {
                throw new GenerationException("No operation of " + spec.source() + " is left after the filters"
                        + (options.tags().isEmpty() ? "" : " tags " + new TreeSet<>(options.tags()))
                        + (options.paths().isEmpty() ? "" : " paths " + options.paths()) + ".");
            }
            return selected;
        }

        /** {@code *} matches any run of characters ({@code /} included). */
        private static Pattern glob(String glob) {
            return Pattern.compile(String.join(".*", java.util.Arrays.stream(glob.trim().split("\\*+", -1))
                    .map(Pattern::quote).toList()));
        }

        // ---- one operation ----

        private Map<String, Object> operation(Candidate candidate) {
            var where = "Operation '" + candidate.name() + "'";
            var op = candidate.operation();
            var result = new LinkedHashMap<String, Object>();
            putIfPresent(result, "title", line(op.path("summary").asText(null), 120));
            putIfPresent(result, "description", paragraph(op.path("description").asText(null), 300));
            result.put("method", candidate.method().toUpperCase(Locale.ROOT));

            var inputs = new LinkedHashMap<String, Map<String, Object>>();
            var taken = new LinkedHashSet<String>();
            var pathInputs = new LinkedHashMap<String, String>();
            var query = new LinkedHashMap<String, String>();
            var headers = new LinkedHashMap<String, String>();

            for (var parameter : parameters(candidate)) {
                var name = parameter.path("name").asText("");
                var in = parameter.path("in").asText("");
                if (name.isBlank()) {
                    continue;
                }
                var schema = parameter.has("schema") ? parameter.path("schema") : firstContentSchema(parameter.path("content"));
                switch (in) {
                    case "path" -> {
                        var input = input(where, name, "path", taken);
                        inputs.put(input, inputSpec(schema, true, parameter.path("description").asText(null)));
                        pathInputs.put(name, input);
                    }
                    case "query" -> {
                        var input = input(where, name, "query", taken);
                        inputs.put(input, inputSpec(schema, parameter.path("required").asBoolean(false),
                                parameter.path("description").asText(null)));
                        query.put(name, "${" + input + "}");
                        if ("array".equals(document.type(schema))) {
                            note(where + ": query parameter '" + name + "' is a list; it is sent as one value — give it"
                                    + " joined the way the API expects (join(" + input + ", ',')).");
                        }
                    }
                    case "header" -> {
                        if (RESERVED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                            if ("authorization".equalsIgnoreCase(name)) {
                                note(where + ": the Authorization header parameter is left out — the step's auth sets it.");
                            }
                            continue;
                        }
                        var input = input(where, name, "header", taken);
                        inputs.put(input, inputSpec(schema, parameter.path("required").asBoolean(false),
                                parameter.path("description").asText(null)));
                        headers.put(name, "${" + input + "}");
                    }
                    default -> note(where + ": " + in + " parameter '" + name + "' is left out (" + in
                            + " parameters are not supported" + (parameter.path("required").asBoolean(false)
                            ? "; it is required, so add it to headers by hand" : "") + ").");
                }
            }
            // A {name} in the path that no parameter declares is still a required input.
            var pathMatcher = PATH_PARAMETER.matcher(candidate.path());
            var path = new StringBuilder();
            while (pathMatcher.find()) {
                var name = pathMatcher.group(1);
                var input = pathInputs.get(name);
                if (input == null) {
                    input = input(where, name, "path", taken);
                    inputs.put(input, inputSpec(null, true, null));
                    pathInputs.put(name, input);
                }
                pathMatcher.appendReplacement(path, Matcher.quoteReplacement("${" + input + "}"));
            }
            pathMatcher.appendTail(path);
            result.put("path", path.toString());

            if (!requestBody(candidate, where, inputs, taken, headers, result)) {
                return null;
            }

            if (!query.isEmpty()) {
                result.put("query", query);
            }
            if (!headers.isEmpty()) {
                result.put("headers", headers);
            }
            if (!inputs.isEmpty()) {
                result.put("input", inputs);
            }
            // body / bodyTemplate were put by requestBody(); keep them after the inputs, as hand-written files do.
            for (var field : List.of("body", "bodyTemplate")) {
                if (result.containsKey(field)) {
                    result.put(field, result.remove(field));
                }
            }
            var output = output(candidate, where);
            if (!output.isEmpty()) {
                result.put("output", output);
            }
            var errors = errors(candidate.operation());
            if (!errors.isEmpty()) {
                result.put("errors", errors);
            }
            return result;
        }

        /** The input for {@code raw}; says so when it is named after a word expressions cannot use as a name. */
        private String input(String where, String raw, String location, Set<String> taken) {
            var input = claim(raw, location, taken);
            if (!Names.identifier(raw).equals(Names.inputName(raw))) {
                note(where + ": " + location + " '" + raw + "' is the input " + input + " — '" + raw
                        + "' is a word of the expression language. It is sent as '" + raw + "'.");
            }
            return input;
        }

        /** The operation's parameters, its path item's included (the operation's win on the same name and place). */
        private List<JsonNode> parameters(Candidate candidate) {
            var byKey = new LinkedHashMap<String, JsonNode>();
            for (var source : List.of(candidate.pathItem().path("parameters"), candidate.operation().path("parameters"))) {
                for (var node : source) {
                    var parameter = document.resolve(node);
                    if (parameter.isObject()) {
                        byKey.put(parameter.path("in").asText() + ":" + parameter.path("name").asText(), parameter);
                    }
                }
            }
            return List.copyOf(byKey.values());
        }

        /** Adds the request body's inputs and template; false when the body cannot be sent (the operation is left out). */
        private boolean requestBody(Candidate candidate, String where, Map<String, Map<String, Object>> inputs,
                                 Set<String> taken, Map<String, String> headers, Map<String, Object> result) {
            var body = document.resolve(candidate.operation().path("requestBody"));
            if (!body.isObject() || !body.path("content").isObject() || body.path("content").isEmpty()) {
                return true;
            }
            var required = body.path("required").asBoolean(false);
            var content = body.path("content");
            var mediaType = chooseMediaType(content);
            if (mediaType == null) {
                var types = new ArrayList<String>();
                content.fieldNames().forEachRemaining(types::add);
                note(where + " is left out: its request body (" + String.join(", ", types) + ") is not one HTTP_CALL"
                        + " sends — JSON, form and text bodies are; send it with a worker.");
                return false;
            }
            var schema = document.schema(content.path(mediaType).path("schema"));
            var properties = schema.path("properties");
            var requiredNames = new LinkedHashSet<String>();
            schema.path("required").forEach(name -> requiredNames.add(name.asText()));
            var isJson = isJson(mediaType);
            var isForm = mediaType.equalsIgnoreCase("application/x-www-form-urlencoded");
            boolean structured = (isJson || isForm) && properties.isObject() && !properties.isEmpty()
                    && !schema.has("oneOf") && !schema.has("anyOf");

            if (isJson && !mediaType.equalsIgnoreCase("application/json") && !mediaType.contains("*")) {
                headers.put("Content-Type", mediaType); // merge-patch+json, vnd.api+json: another meaning, or a 415
            }
            if (isJson && structured) {
                var template = new LinkedHashMap<String, Object>();
                properties.properties().forEach(property -> {
                    var propertySchema = document.schema(property.getValue());
                    if (propertySchema.path("readOnly").asBoolean(false)) {
                        return;
                    }
                    var input = input(where, property.getKey(), "body", taken);
                    inputs.put(input, inputSpec(property.getValue(), required && requiredNames.contains(property.getKey()), null));
                    template.put(property.getKey(), "${" + input + "}");
                });
                result.put("body", template);
                return true;
            }
            if (isForm && structured) {
                // formEncode percent-encodes every value and leaves out the members whose input was not given,
                // so optional fields are inputs like the required ones.
                var members = new ArrayList<String>();
                properties.properties().forEach(property -> {
                    if (document.schema(property.getValue()).path("readOnly").asBoolean(false)) {
                        return;
                    }
                    var input = input(where, property.getKey(), "body", taken);
                    inputs.put(input, inputSpec(property.getValue(), required && requiredNames.contains(property.getKey()), null));
                    members.add("'" + property.getKey().replace("\\", "\\\\").replace("'", "\\'") + "': " + input);
                });
                headers.put("Content-Type", mediaType);
                result.put("bodyTemplate", "${formEncode({" + String.join(", ", members) + "})}");
                return true;
            }
            var input = claim("body", "request", taken);
            if (isJson || isForm) {
                inputs.put(input, inputSpec(content.path(mediaType).path("schema"), required, "The request body."));
                if (isJson) {
                    result.put("body", "${" + input + "}");
                } else {
                    headers.put("Content-Type", mediaType);
                    result.put("bodyTemplate", "${" + input + "}");
                    note(where + ": the form body is one text input (" + input + "), sent as given — URL-encoded.");
                }
            } else {
                var spec = new LinkedHashMap<String, Object>();
                spec.put("type", "string");
                if (required) {
                    spec.put("required", true);
                }
                spec.put("description", "The request body (" + mediaType + ").");
                inputs.put(input, spec);
                headers.put("Content-Type", mediaType);
                result.put("bodyTemplate", "${" + input + "}");
            }
            return true;
        }

        private static String chooseMediaType(JsonNode content) {
            var types = new ArrayList<String>();
            content.fieldNames().forEachRemaining(types::add);
            for (var preference : List.<java.util.function.Predicate<String>>of(
                    type -> type.equalsIgnoreCase("application/json"),
                    Run::isJson,
                    type -> type.equalsIgnoreCase("application/x-www-form-urlencoded"),
                    type -> type.toLowerCase(Locale.ROOT).startsWith("text/"),
                    type -> type.toLowerCase(Locale.ROOT).matches("application/(.+\\+)?xml"))) {
                for (var type : types) {
                    if (preference.test(type)) {
                        return type;
                    }
                }
            }
            return null;
        }

        private static boolean isJson(String mediaType) {
            var type = mediaType.toLowerCase(Locale.ROOT);
            return type.equals("application/json") || type.endsWith("+json") || type.startsWith("application/json;");
        }

        private JsonNode firstContentSchema(JsonNode content) {
            if (!content.isObject() || content.isEmpty()) {
                return null;
            }
            return content.properties().iterator().next().getValue().path("schema");
        }

        private Map<String, Object> inputSpec(JsonNode schemaNode, boolean required, String description) {
            var spec = new LinkedHashMap<String, Object>();
            var schema = schemaNode == null ? null : document.schema(schemaNode);
            var type = schemaNode == null ? null : document.type(schemaNode);
            if (type != null || schemaNode == null) {
                spec.put("type", type == null ? "string" : type);
            }
            if (required) {
                spec.put("required", true);
            }
            var text = paragraph(description != null ? description
                    : schema == null ? null : schema.path("description").asText(null), 200);
            var values = schema == null ? null : schema.path("enum");
            if (values != null && values.isArray() && !values.isEmpty()) {
                var listed = new ArrayList<String>();
                values.forEach(value -> listed.add(value.asText()));
                var oneOf = "One of: " + summary(listed, 10) + ".";
                text = text == null ? oneOf : text.endsWith(".") ? text + " " + oneOf : text + ". " + oneOf;
            }
            putIfPresent(spec, "description", text);
            return spec;
        }

        // ---- outputs and errors ----

        private Map<String, Object> output(Candidate candidate, String where) {
            var outputs = new LinkedHashMap<String, Object>();
            var responses = candidate.operation().path("responses");
            JsonNode success = null;
            var codes = new TreeMap<String, JsonNode>();
            responses.properties().forEach(entry -> codes.put(entry.getKey().toUpperCase(Locale.ROOT), entry.getValue()));
            for (var entry : codes.entrySet()) {
                if (entry.getKey().matches("2(\\d\\d|XX)")) {
                    success = document.resolve(entry.getValue());
                    break;
                }
            }
            if (success == null || !success.path("content").isObject()) {
                return outputs;
            }
            String mediaType = null;
            for (var type : (Iterable<String>) success.path("content")::fieldNames) {
                if (isJson(type)) {
                    mediaType = type;
                    break;
                }
            }
            if (mediaType == null) {
                var types = new ArrayList<String>();
                success.path("content").fieldNames().forEachRemaining(types::add);
                if (!types.isEmpty()) {
                    note(where + ": its response (" + String.join(", ", types) + ") is not declared as JSON, so it has no"
                            + " outputs. A step reads it as text with output: { variable: \"body\" }.");
                }
                return outputs;
            }
            var schemaNode = success.path("content").path(mediaType).path("schema");
            var schema = document.schema(schemaNode);
            var properties = schema.path("properties");
            if (!properties.isObject() || properties.isEmpty() || schema.has("oneOf") || schema.has("anyOf")) {
                var result = new LinkedHashMap<String, Object>();
                var type = document.type(schemaNode);
                if (type != null) {
                    result.put("type", type);
                }
                result.put("from", "body");
                result.put("description", "The response body.");
                outputs.put("result", result);
                return outputs;
            }
            var required = new LinkedHashSet<String>();
            schema.path("required").forEach(name -> required.add(name.asText()));
            var ordered = new ArrayList<String>();
            properties.fieldNames().forEachRemaining(name -> {
                if (required.contains(name)) {
                    ordered.add(name);
                }
            });
            properties.fieldNames().forEachRemaining(name -> {
                if (!required.contains(name)) {
                    ordered.add(name);
                }
            });
            ordered.removeIf(name -> document.schema(properties.path(name)).path("writeOnly").asBoolean(false));
            var taken = new LinkedHashSet<String>();
            var kept = ordered.stream().limit(options.maxOutputs()).toList();
            for (var property : kept) {
                var result = new LinkedHashMap<String, Object>();
                var type = document.type(properties.path(property));
                if (type != null) {
                    result.put("type", type);
                }
                result.put("from", Names.member("body", property));
                putIfPresent(result, "description",
                        paragraph(document.schema(properties.path(property)).path("description").asText(null), 200));
                outputs.put(Names.unique(Names.identifier(property), taken), result);
            }
            if (ordered.size() > kept.size()) {
                note(where + ": the response has more properties than outputs (maxOutputs " + options.maxOutputs()
                        + "); not mapped: " + summary(ordered.subList(kept.size(), ordered.size()))
                        + ". A step reads any of them with output: { variable: \"body.<property>\" }.");
            }
            return outputs;
        }

        private Map<String, Object> errors(JsonNode operation) {
            var errors = new LinkedHashMap<String, Object>();
            var codes = new TreeSet<Integer>();
            operation.path("responses").fieldNames().forEachRemaining(code -> {
                if (code.matches("4\\d\\d")) {
                    codes.add(Integer.valueOf(code));
                }
            });
            for (var code : codes) {
                var error = new LinkedHashMap<String, Object>();
                error.put("when", "status == " + code);
                if (code == 429) {
                    error.put("retryable", true);
                }
                errors.put(ERROR_NAMES.getOrDefault(code, "status_" + code), error);
            }
            return errors;
        }

        // ---- security ----

        /** The schemes (and their scopes) an operation requires: its own security, else the document's. */
        private Map<String, Set<String>> security(JsonNode root, JsonNode operation) {
            var requirements = operation.has("security") ? operation.path("security") : root.path("security");
            var schemes = new LinkedHashMap<String, Set<String>>();
            for (var requirement : requirements) {
                requirement.properties().forEach(entry -> {
                    var scopes = schemes.computeIfAbsent(entry.getKey(), s -> new TreeSet<>());
                    entry.getValue().forEach(scope -> scopes.add(scope.asText()));
                });
            }
            return schemes;
        }

        private Map<String, Object> auth(JsonNode root, Map<String, Set<String>> required) {
            var declared = root.path("components").path("securitySchemes");
            var schemes = new LinkedHashMap<String, Set<String>>(required);
            if (schemes.isEmpty() && declared.isObject() && !declared.isEmpty()) {
                // Declared but required nowhere — a common slip; better a hint than nothing.
                declared.fieldNames().forEachRemaining(name -> schemes.put(name, new TreeSet<>()));
                note("The document declares security schemes but no operation requires one: auth lists them all.");
            }
            var types = new LinkedHashSet<String>();
            var scopes = new TreeSet<String>();
            schemes.forEach((name, schemeScopes) -> {
                var scheme = document.resolve(declared.path(name));
                if (!scheme.isObject()) {
                    note("Security scheme '" + name + "' is required but not declared in components.securitySchemes.");
                    return;
                }
                var mapped = credentialTypes(name, scheme);
                types.addAll(mapped);
                if (mapped.stream().anyMatch(type -> type.startsWith("oauth2-"))) {
                    scopes.addAll(schemeScopes);
                }
            });
            if (types.isEmpty()) {
                return null;
            }
            var auth = new LinkedHashMap<String, Object>();
            auth.put("types", List.copyOf(types));
            if (!scopes.isEmpty()) {
                auth.put("scopes", List.copyOf(scopes));
            }
            return auth;
        }

        private List<String> credentialTypes(String name, JsonNode scheme) {
            var type = scheme.path("type").asText("");
            switch (type) {
                case "http" -> {
                    var httpScheme = scheme.path("scheme").asText("").toLowerCase(Locale.ROOT);
                    if (httpScheme.equals("basic")) {
                        credentialHints.add(name + ": a basic credential (username and password).");
                        return List.of("basic");
                    }
                    if (httpScheme.equals("bearer")) {
                        credentialHints.add(name + ": a bearer credential (the token"
                                + (scheme.has("bearerFormat") ? ", " + scheme.path("bearerFormat").asText() : "") + ").");
                        return List.of("bearer");
                    }
                    note("Security scheme '" + name + "' (http " + httpScheme + ") has no EventConductor credential type.");
                    return List.of();
                }
                case "apiKey" -> {
                    var in = scheme.path("in").asText("header");
                    var parameter = scheme.path("name").asText("");
                    if (in.equals("cookie")) {
                        note("Security scheme '" + name + "' sends its key in a cookie, which credentials do not do.");
                        return List.of();
                    }
                    credentialHints.add(name + ": an api-key credential with header: " + parameter
                            + (in.equals("query") ? " and in: query" : "") + ".");
                    return List.of("api-key");
                }
                case "oauth2" -> {
                    var flows = scheme.path("flows");
                    var mapped = new ArrayList<String>();
                    if (flows.has("authorizationCode")) {
                        mapped.add("oauth2-authorization-code");
                        credentialHints.add(name + ": oauth2-authorization-code — authorization URL "
                                + flows.path("authorizationCode").path("authorizationUrl").asText("?") + ", token URL "
                                + flows.path("authorizationCode").path("tokenUrl").asText("?") + ".");
                    }
                    if (flows.has("clientCredentials")) {
                        mapped.add("oauth2-client-credentials");
                        credentialHints.add(name + ": an oauth2-client-credentials credential with tokenUrl "
                                + flows.path("clientCredentials").path("tokenUrl").asText("?") + ".");
                    }
                    if (flows.has("implicit") || flows.has("password")) {
                        note("Security scheme '" + name + "': the implicit and password flows are not run by"
                                + " EventConductor — a token got through them is a bearer credential.");
                    }
                    // A token got elsewhere (a CLI, a console) works as well.
                    mapped.add("bearer");
                    return mapped;
                }
                case "openIdConnect" -> {
                    credentialHints.add(name + ": OpenID Connect (" + scheme.path("openIdConnectUrl").asText("?")
                            + ") — an oauth2-authorization-code credential, or a bearer token.");
                    return List.of("oauth2-authorization-code", "bearer");
                }
                default -> {
                    note("Security scheme '" + name + "' (" + type + ") has no EventConductor credential type.");
                    return List.of();
                }
            }
        }

        // ---- the file ----

        private String text(Map<String, Object> connector, JsonNode info, String openapi) {
            String yaml;
            try {
                yaml = YAML.writeValueAsString(connector);
            } catch (JsonProcessingException e) {
                throw new GenerationException("Could not write the connector as YAML", e);
            }
            var header = new StringBuilder();
            header.append("# Generated from ").append(spec.source());
            var apiTitle = line(info.path("title").asText(null), 80);
            if (apiTitle != null) {
                header.append(" (").append(apiTitle);
                var apiVersion = line(info.path("version").asText(null), 40);
                header.append(apiVersion == null ? "" : " " + apiVersion).append(", OpenAPI ").append(line(openapi, 10)).append(")");
            }
            header.append(" by the EventConductor connector generator.\n")
                    .append("# A starting point: this file is now the source of truth. Review it, keep the operations and\n")
                    .append("# outputs your processes use, and give it a new version when a request or an output changes.\n");
            if (!credentialHints.isEmpty()) {
                header.append("#\n# Credentials (a step's auth: { credential: NAME } names one):\n");
                credentialHints.stream().distinct().forEach(hint -> header.append("#   - ").append(comment(hint)).append('\n'));
            }
            if (!notes.isEmpty()) {
                header.append("#\n# Notes:\n");
                notes.forEach(note -> header.append("#   - ").append(comment(note)).append('\n'));
            }
            return header + "\n" + yaml;
        }

        private static String comment(String text) {
            return text.replaceAll("[\\r\\n]+", " ");
        }
    }

    // ---- text helpers ----

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /** One line, at most {@code max} characters; null for nothing. */
    static String line(String text, int max) {
        if (text == null) {
            return null;
        }
        var line = text.replaceAll("\\s+", " ").trim();
        if (line.isEmpty()) {
            return null;
        }
        return line.length() <= max ? line : line.substring(0, max - 1).trim() + "…";
    }

    /** The first paragraph, as one line of at most {@code max} characters; null for nothing. */
    static String paragraph(String text, int max) {
        if (text == null) {
            return null;
        }
        var first = text.strip().split("\\n\\s*\\n", 2)[0];
        return line(first, max);
    }

    private static String summary(List<String> names) {
        return summary(names, 30);
    }

    private static String summary(List<String> names, int max) {
        return names.size() <= max ? String.join(", ", names)
                : String.join(", ", names.subList(0, max)) + " and " + (names.size() - max) + " more";
    }

    /** {@code raw} as an input name not yet taken; on a clash, prefixed by where it comes from ({@code bodyId}). */
    private static String claim(String raw, String location, Set<String> taken) {
        var name = Names.inputName(raw);
        if (!taken.contains(name)) {
            taken.add(name);
            return name;
        }
        return Names.unique(Names.identifier(location + "_" + name), taken);
    }

    private OpenApiConnectorGenerator() {
    }
}
