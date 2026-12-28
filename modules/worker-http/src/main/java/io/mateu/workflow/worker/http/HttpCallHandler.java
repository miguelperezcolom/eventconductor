package io.mateu.workflow.worker.http;

import io.mateu.workflow.json.WholeJson;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.template.Templates;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The built-in {@code http-call} task: makes the request an HTTP_CALL step's engine rendered, and maps
 * the response back into process variables.
 *
 * <ul>
 *   <li>A status in {@code successStatus} (default: any 2xx) completes the step with the
 *       {@code output} expressions evaluated over {@code {status, headers, body}} (the body parsed when
 *       it is JSON).</li>
 *   <li>Anything else fails it with code {@code HTTP_<status>} and the start of the body as the reason;
 *       an I/O error or timeout fails it with {@code HTTP_IO}. Whether the step's {@code retries} apply
 *       is {@code retryOn} (default {@code [5xx, io]}): a failure outside it is final. {@code connect} is the part
 *       of {@code io} where the request was not sent ({@link Sending}).</li>
 *   <li>Named {@code errors} are checked first, on any status, in order: the first whose {@code when} holds
 *       fails the step with its name as the code (retried only with {@code retryable: true}). Then
 *       {@code errorWhen}, on a response the status accepted, fails it with {@code HTTP_ERROR}, final.</li>
 *   <li>The step execution id goes out as {@code Idempotency-Key}, the same on every retry of the step,
 *       so a server that honours it applies a retried call once.</li>
 * </ul>
 */
public class HttpCallHandler implements TaskHandler<HttpCallHandler.Input, Map<String, Object>> {

    /**
     * The task variable the engine renders the request into. The task carries every process variable
     * too; they are the engine's business here (the request is already rendered), so they are ignored.
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Input(JsonNode __http) {
    }

    private static final Logger log = LoggerFactory.getLogger(HttpCallHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int REASON_BODY_CHARS = 1_000;

    private final HttpWorkerProperties properties;
    private final SecretResolver secrets;
    private final HostGuard hostGuard;
    private final OAuth2TokenCache tokens;
    private final HttpCallMetrics metrics;
    private final Map<String, HttpClient> clients = new ConcurrentHashMap<>();
    /** Where {@code auth: { credential: NAME }} is resolved; null when no credential store is reachable. */
    private final java.util.function.Supplier<io.mateu.workflow.worker.api.credentials.CredentialResolver> credentials;

    public HttpCallHandler(HttpWorkerProperties properties, SecretResolver secrets, HostGuard hostGuard,
                           HttpCallMetrics metrics) {
        this(properties, secrets, hostGuard, metrics, () -> null);
    }

    /**
     * @param credentials the credential store's resolver — looked up at each call, so it may be registered
     *                    after this handler; returning null means steps naming a credential fail
     */
    public HttpCallHandler(HttpWorkerProperties properties, SecretResolver secrets, HostGuard hostGuard,
                           HttpCallMetrics metrics,
                           java.util.function.Supplier<io.mateu.workflow.worker.api.credentials.CredentialResolver> credentials) {
        this.credentials = credentials == null ? () -> null : credentials;
        this.properties = properties;
        this.secrets = secrets;
        this.hostGuard = hostGuard;
        this.metrics = metrics == null ? HttpCallMetrics.NONE : metrics;
        this.tokens = new OAuth2TokenCache(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build(), properties::getMaxResponseBytes);
    }

    @Override
    public Map<String, Object> handle(Input input, TaskContext context) throws Exception {
        var request = input == null ? null : input.__http();
        if (request == null || !request.isObject()) {
            throw new TaskFailure("HTTP_REQUEST", "the task carries no rendered HTTP request", false);
        }
        var response = exchange(request, context, "HTTP_CALL");
        return outputs(request.path("output"), response.context());
    }

    /**
     * A response whose status is a success: the status, the headers as received, and the (capped) body.
     */
    public record Response(int status, Map<String, List<String>> headers, String body) {

        /** {@code {status, headers, body}} — headers flattened to their first value, lower-case; body parsed when JSON. */
        public Map<String, Object> context() {
            var context = new LinkedHashMap<String, Object>();
            context.put("status", status);
            var flatHeaders = new LinkedHashMap<String, String>();
            headers.forEach((name, values) -> flatHeaders.put(name.toLowerCase(), values.isEmpty() ? null : values.getFirst()));
            context.put("headers", flatHeaders);
            context.put("body", parsed(body));
            return context;
        }
    }

    /**
     * Makes a rendered request — the host guard, the connection, the auth (profile, inline or stored credential,
     * always bound to its hosts), the timeouts and the response cap — and returns the response when its status
     * is a success ({@code successStatus}, default any 2xx) and no response rule fails it (named {@code errors},
     * checked first on any status, and {@code errorWhen}). Every other outcome is a {@link TaskFailure}:
     * a named error, {@code HTTP_ERROR}, {@code HTTP_<status>}, {@code HTTP_IO}, {@code HTTP_FORBIDDEN_HOST}, {@code HTTP_FORBIDDEN_AUTH},
     * {@code HTTP_CREDENTIAL}, {@code HTTP_CONFIG} or {@code HTTP_REQUEST}. Shared by {@code http-call} and
     * {@code http-poll}, so a poll goes through exactly the egress rules a call does.
     *
     * @param kind what is calling, for the log line ({@code HTTP_CALL}, {@code POLL})
     */
    public Response exchange(JsonNode request, TaskContext context, String kind) throws Exception {
        var retryOn = new ArrayList<String>();
        request.path("retryOn").forEach(node -> retryOn.add(node.asText()));
        if (retryOn.isEmpty() && request.path("retryOn").isMissingNode()) {
            retryOn.addAll(List.of("5xx", "io"));
        }
        var connectionName = text(request, "connection");
        var connection = connectionName == null ? null : properties.getConnections().get(connectionName);
        if (connectionName != null && connection == null) {
            throw new TaskFailure("HTTP_CONFIG", "connection '" + connectionName + "' is not configured"
                    + " (workflow.http.connections." + connectionName + ")", false);
        }
        URI uri = uriOf(request, connection);
        if (connection == null) {
            var refusal = hostGuard.check(uri);
            if (refusal != null && refusal.unresolved()) {
                // Not a policy decision: DNS may answer next time, so this is an I/O failure.
                throw failure("HTTP_IO", refusal.reason(), retryOn.contains("io") || retryOn.contains("connect"));
            }
            if (refusal != null) {
                throw new TaskFailure("HTTP_FORBIDDEN_HOST", refusal.reason(), false);
            }
        }
        var method = text(request, "method") == null ? "GET" : text(request, "method");
        var auth = authOf(request, connection);
        if (auth != null) {
            auth.context = context;
            var refusal = credentialRefusal(auth, connection, uri);
            if (refusal != null) {
                throw new TaskFailure("HTTP_FORBIDDEN_AUTH", refusal, false);
            }
        }
        var timeout = connection == null ? properties.getReadTimeout() : connection.getReadTimeout();
        var client = clientFor(connectionName, connection);
        var label = connectionName == null ? uri.getHost() : connectionName;

        var started = System.nanoTime();
        HttpResponse<String> response;
        var sent = new LinkedHashMap<String, Object>();
        var sending = new Sending();
        try {
            try {
                response = send(client, build(request, connection, uri, method, auth, timeout, sent), timeout, sending);
                if (response.statusCode() == 401 && auth != null && "oauth2-client-credentials".equals(auth.profile().getType())) {
                    // The cached token may have been revoked or rotated: fetch a fresh one, once.
                    tokens.invalidate(auth.name());
                    sending = new Sending();
                    response = send(client, build(request, connection, uri, method, auth, timeout, sent), timeout, sending);
                }
            } finally {
                if (context != null && !sent.isEmpty()) {
                    context.observe("request", sent);
                }
            }
        } catch (HttpTimeoutException e) {
            metrics.call(label, "timeout", System.nanoTime() - started);
            throw failure("HTTP_IO", method + " " + redacted(uri) + " timed out", retryable(e, sending, retryOn));
        } catch (IOException e) {
            metrics.call(label, "io", System.nanoTime() - started);
            throw failure("HTTP_IO", method + " " + redacted(uri) + " failed: " + e, retryable(e, sending, retryOn));
        }
        var status = response.statusCode();
        var body = response.body();
        metrics.call(label, String.valueOf(status), System.nanoTime() - started);
        if (context != null) {
            context.observe("response", observedResponse(status, response.headers().map(), body));
        }
        log.info("{} {} {} → {} in {} ms (step {})", kind, method, redacted(uri), status,
                (System.nanoTime() - started) / 1_000_000, context == null ? null : context.stepId());

        var excerpt = body.length() > REASON_BODY_CHARS ? body.substring(0, REASON_BODY_CHARS) + "…" : body;
        var answered = method + " " + redacted(uri) + " answered " + status;
        var responseContext = responseContext(status, response.headers().map(), body);
        // Named errors first, on any status: an API's own error, told apart by name (a catch or an incident
        // can tell channel_not_found from a 500), retried only when the rule says so.
        var errors = request.path("errors");
        if (errors.isObject()) {
            for (var entry : errors.properties()) {
                if (holds(entry.getValue().path("when").asText(null), responseContext, "errors." + entry.getKey() + ".when")) {
                    throw failure(entry.getKey(), answered + ", which is error '" + entry.getKey() + "'"
                            + (excerpt.isBlank() ? "" : ": " + excerpt), entry.getValue().path("retryable").asBoolean(false));
                }
            }
        }
        if (!isSuccess(status, request.path("successStatus"))) {
            throw failure("HTTP_" + status, answered + (excerpt.isBlank() ? "" : ": " + excerpt), retryable(status, retryOn));
        }
        var errorWhen = text(request, "errorWhen");
        if (errorWhen != null && holds(errorWhen, responseContext, "errorWhen")) {
            throw failure("HTTP_ERROR", answered + " but errorWhen (" + errorWhen + ") holds"
                    + (excerpt.isBlank() ? "" : ": " + excerpt), false);
        }
        return new Response(status, response.headers().map(), body);
    }

    /** Whether a response rule holds; a rule that cannot be evaluated is a definition error, final. */
    private static boolean holds(String expression, Map<String, Object> context, String where) {
        if (expression == null || expression.isBlank()) {
            return false;
        }
        Object value;
        try {
            value = Templates.render("${" + expression + "}", context);
        } catch (Templates.TemplateException e) {
            throw new TaskFailure("HTTP_OUTPUT", where + ": " + e.getMessage(), false);
        }
        return Boolean.TRUE.equals(value) || "true".equals(value);
    }

    /** Sends the request and reads its (capped) body within {@code timeout} — headers and body. */
    private HttpResponse<String> send(HttpClient client, HttpRequest request, Duration timeout, Sending sending)
            throws IOException {
        var max = properties.getMaxResponseBytes();
        return BoundedExchange.send(client, sending.of(request), timeout, max,
                "the response is larger than " + max + " bytes (workflow.http.max-response-bytes)");
    }

    private HttpRequest build(JsonNode request, HttpWorkerProperties.Connection connection, URI uri, String method,
                              ResolvedAuth auth, Duration timeout, Map<String, Object> sent) throws IOException {
        var builder = HttpRequest.newBuilder().timeout(timeout);
        var headers = new LinkedHashMap<String, String>();
        if (connection != null) {
            headers.putAll(connection.getHeaders());
        }
        request.path("headers").properties().forEach(entry -> headers.put(entry.getKey(), entry.getValue().asText()));
        var idempotencyHeader = connection == null ? "Idempotency-Key" : connection.getIdempotencyHeader();
        var idempotencyKey = text(request, "idempotencyKey");
        if (idempotencyKey != null && idempotencyHeader != null && !"none".equalsIgnoreCase(idempotencyHeader)) {
            headers.putIfAbsent(idempotencyHeader, idempotencyKey);
        }
        var body = text(request, "body");
        if (body != null && headers.keySet().stream().noneMatch(name -> name.equalsIgnoreCase("Content-Type"))) {
            headers.put("Content-Type", "json".equals(text(request, "bodyKind")) ? "application/json" : "text/plain; charset=utf-8");
        }
        var target = uri;
        var beforeAuth = new LinkedHashMap<>(headers);
        if (auth != null) {
            target = auth.apply(headers, uri);
        }
        for (var header : headers.entrySet()) {
            try {
                builder.header(header.getKey(), header.getValue());
            } catch (IllegalArgumentException refused) {
                // A line break or control character in the value, a name that is not a token, or one the
                // client sets itself (Host, Content-Length…): the same request is refused every time, so
                // it is not worth a retry. The name only — the value may be a credential.
                throw new TaskFailure("HTTP_REQUEST", "the request header '" + printable(header.getKey())
                        + "' cannot be sent: its name or its value is not a legal HTTP header (a line break or"
                        + " control character, or a header the HTTP client sets itself)", false);
            }
        }
        sent.clear();
        sent.put("method", method);
        // Query values may carry personal data, and an api-key profile may have put a key there.
        sent.put("url", target.equals(uri) ? uri.toString() : redacted(target));
        sent.put("headers", redactedHeaders(headers, beforeAuth));
        if (auth != null) {
            sent.put("auth", auth.name().startsWith("inline:") ? "inline" : auth.name());
        }
        if (body != null) {
            sent.put("body", body);
        }
        builder.uri(target);
        try {
            builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException refused) {
            throw new TaskFailure("HTTP_REQUEST", "'" + printable(method) + "' is not an HTTP method", false);
        }
        return builder.build();
    }

    /** A name from the definition, safe in a failure reason: bounded, and without control characters. */
    private static String printable(String name) {
        var cut = name.length() > 80 ? name.substring(0, 80) + "…" : name;
        return cut.replaceAll("\\p{Cntrl}", "?");
    }

    private URI uriOf(JsonNode request, HttpWorkerProperties.Connection connection) {
        String base;
        if (connection != null) {
            var path = text(request, "path");
            var root = connection.getBaseUrl() == null ? "" : connection.getBaseUrl();
            base = path == null || path.isBlank() ? root
                    : (root.endsWith("/") ? root.substring(0, root.length() - 1) : root) + (path.startsWith("/") ? path : "/" + path);
        } else {
            base = text(request, "url");
            if (base == null) {
                throw new TaskFailure("HTTP_REQUEST", "the request has neither a connection nor a url", false);
            }
        }
        var query = new StringBuilder();
        request.path("query").properties().forEach(entry -> {
            query.append(query.isEmpty() ? "" : "&")
                    .append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(entry.getValue().asText(), StandardCharsets.UTF_8));
        });
        var full = query.isEmpty() ? base : base + (base.contains("?") ? "&" : "?") + query;
        URI uri;
        try {
            uri = URI.create(full);
        } catch (IllegalArgumentException e) {
            throw new TaskFailure("HTTP_REQUEST", "not a valid URL: " + full, false);
        }
        if (connection != null && connection.getBaseUrl() != null && !connection.getBaseUrl().isBlank()) {
            confine(uri, connection.getBaseUrl());
        }
        var path = uri.getRawPath() == null ? "" : uri.getRawPath();
        for (var segment : path.split("/", -1)) {
            // Literal dot segments of a url are its author's; of a connection's path, confine has refused them.
            if (!segment.equals("..") && climbs(segment)) {
                throw new TaskFailure("HTTP_REQUEST", "the path " + path + " has an encoded '..' segment: a value"
                        + " in a path is one segment of it", false);
            }
        }
        return uri;
    }

    /**
     * Refuses a request whose path does not stay under its connection's base URL. A connection is an address and
     * the credential that goes with it; a step adds a path <em>under</em> it. The engine percent-encodes the
     * values a definition interpolates into a path, so this is the second line, for a path that still arrives
     * with a way out in it — a literal {@code ..} in a definition, a value an expression encoded itself, a
     * request rendered by an engine older than that rule: {@code /charges/../admin/refunds} is not a charge.
     * A dot segment is refused however it is spelled ({@code %2e%2e} is the same segment to the server).
     */
    private static void confine(URI uri, String baseUrl) {
        URI base;
        try {
            base = URI.create(baseUrl);
        } catch (IllegalArgumentException e) {
            return; // not ours to report: the request itself fails on it
        }
        var path = uri.getRawPath() == null ? "" : uri.getRawPath();
        for (var segment : path.split("/", -1)) {
            var plain = segment.replace("%2e", ".").replace("%2E", ".");
            if (plain.equals(".") || plain.equals("..")) {
                throw new TaskFailure("HTTP_REQUEST", "the path " + path + " has a '" + plain
                        + "' segment: a request stays under its connection's base URL", false);
            }
        }
        var basePath = base.getRawPath() == null ? "" : base.getRawPath();
        if (basePath.endsWith("/")) {
            basePath = basePath.substring(0, basePath.length() - 1);
        }
        boolean sameServer = java.util.Objects.equals(lower(base.getScheme()), lower(uri.getScheme()))
                && java.util.Objects.equals(lower(base.getRawAuthority()), lower(uri.getRawAuthority()));
        boolean under = path.equals(basePath) || path.startsWith(basePath + "/");
        if (!sameServer || !under) {
            throw new TaskFailure("HTTP_REQUEST", "the request would go to " + uri.getScheme() + "://"
                    + uri.getRawAuthority() + path + ", which is not under its connection's base URL", false);
        }
    }

    /**
     * Whether a segment, decoded, has a {@code ..} between separators. A separator alone is part of the value
     * ({@code group%2Fproject}).
     */
    private static boolean climbs(String segment) {
        var plain = segment;
        for (var decoded = decodedOnce(plain); !decoded.equals(plain); decoded = decodedOnce(plain)) {
            plain = decoded;
        }
        for (var part : plain.split("[/\\\\]", -1)) {
            // What follows a ';' is a parameter of the segment.
            var parameters = part.indexOf(';');
            if ((parameters < 0 ? part : part.substring(0, parameters)).equals("..")) {
                return true;
            }
        }
        return false;
    }

    private static final java.util.regex.Pattern ESCAPE = java.util.regex.Pattern.compile("%([0-9a-fA-F]{2})");

    /** Each {@code %XX} replaced by its byte; shorter whenever there was one, so repeating it ends. */
    private static String decodedOnce(String text) {
        return text.indexOf('%') < 0 ? text : ESCAPE.matcher(text).replaceAll(escape ->
                java.util.regex.Matcher.quoteReplacement(String.valueOf((char) Integer.parseInt(escape.group(1), 16))));
    }

    private static String lower(String text) {
        return text == null ? null : text.toLowerCase(java.util.Locale.ROOT);
    }

    /** The auth to apply: the step's (profile name or inline block), else the connection's default. */
    private ResolvedAuth authOf(JsonNode request, HttpWorkerProperties.Connection connection) {
        var node = request.path("auth");
        if (node.isTextual()) {
            return profile(node.asText());
        }
        if (node.isObject() && node.has("credential")) {
            var accepts = new java.util.ArrayList<String>();
            node.path("accepts").forEach(type -> accepts.add(type.asText()));
            return stored(node.path("credential").asText(), accepts);
        }
        if (node.isObject()) {
            var inline = JSON.convertValue(node, HttpWorkerProperties.AuthProfile.class);
            return new ResolvedAuth("inline:" + node, inline, true);
        }
        if (connection != null && connection.getAuth() != null && !connection.getAuth().isBlank()) {
            return profile(connection.getAuth());
        }
        return null;
    }

    /**
     * Why the credentials of {@code auth} may not go to {@code uri}, or null when they may. Checked before
     * any secret is resolved, so a refused call sends nothing — not even to a token endpoint.
     *
     * <ul>
     *   <li>A named profile with {@code hosts} goes only to a matching host — absolute URL or connection.</li>
     *   <li>A named profile without {@code hosts} goes through a connection (bound to its base URL), or to an
     *       absolute URL only when {@code allowed-hosts} is set (and the host already passed it).</li>
     *   <li>An inline block that references {@code ${secret:…}} values goes through a connection, or to an
     *       absolute URL only when {@code allowed-hosts} is set.</li>
     * </ul>
     * {@code workflow.http.credentials-to-any-host=true} lifts these limits.
     */
    String credentialRefusal(ResolvedAuth auth, HttpWorkerProperties.Connection connection, URI uri) {
        var host = uri.getHost() == null ? "" : uri.getHost();
        if (auth.stored != null) {
            // A stored credential is bound to the hosts its owner listed, whatever the switches below say:
            // through a connection or to an absolute URL, it goes to those hosts or nowhere.
            return auth.stored.hosts().stream().anyMatch(pattern -> HostGuard.matches(pattern, host)) ? null
                    : "credential '" + auth.stored.name() + "' may not be sent to host '" + host
                            + "': it is bound to " + auth.stored.hosts();
        }
        if (properties.isCredentialsToAnyHost()) {
            return null;
        }
        var allowedHostsSet = hostGuard.restricted();
        var profile = auth.profile();
        if (!auth.fromDefinition) {
            var hosts = profile.getHosts() == null ? List.<String>of() : profile.getHosts();
            if (!hosts.isEmpty()) {
                return hosts.stream().anyMatch(pattern -> HostGuard.matches(pattern, host)) ? null
                        : "auth profile '" + auth.name() + "' may not be sent to host '" + host
                                + "': it is not in workflow.http.auth." + auth.name() + ".hosts";
            }
            if (connection != null || allowedHostsSet) {
                return null;
            }
            return "auth profile '" + auth.name() + "' may not be sent to an absolute URL (host '" + host
                    + "'): list the hosts it may reach in workflow.http.auth." + auth.name()
                    + ".hosts (or restrict workflow.http.allowed-hosts), or call through a connection";
        }
        // An inline token endpoint is an absolute URL its author chose, whatever the call itself goes through:
        // with allowed-hosts empty (set, it is checked against them when the token is fetched) the client
        // secret goes to the connection's own host or nowhere.
        if (!allowedHostsSet && "oauth2-client-credentials".equals(profile.getType()) && referencesSecrets(profile)
                && !sameHost(profile.getTokenUri(), connection)) {
            return "an inline auth block's ${secret:…} credentials may not be sent to its token endpoint (host '"
                    + hostOf(profile.getTokenUri()) + "') while workflow.http.allowed-hosts is empty: restrict it,"
                    + " or use an auth profile (workflow.http.auth)";
        }
        if (connection != null || allowedHostsSet || !(referencesSecrets(profile) || "on-behalf-of".equals(profile.getType()))) {
            return null;
        }
        if ("on-behalf-of".equals(profile.getType())) {
            return "an inline on-behalf-of block may not send the user's token to an absolute URL (host '" + host
                    + "') while workflow.http.allowed-hosts is empty: restrict it, or call through a connection";
        }
        return "an inline auth block's ${secret:…} credentials may not be sent to an absolute URL (host '" + host
                + "') while workflow.http.allowed-hosts is empty: restrict it, or call through a connection";
    }

    private static String hostOf(String url) {
        try {
            var host = url == null ? null : URI.create(url.trim()).getHost();
            return host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /** Whether {@code url} is on the host the connection is bound to; never without a connection. */
    private static boolean sameHost(String url, HttpWorkerProperties.Connection connection) {
        var host = hostOf(url);
        return connection != null && !host.isEmpty() && host.equals(hostOf(connection.getBaseUrl()));
    }

    private static boolean referencesSecrets(HttpWorkerProperties.AuthProfile profile) {
        return java.util.stream.Stream.of(profile.getUsername(), profile.getPassword(), profile.getToken(),
                        profile.getValue(), profile.getClientId(), profile.getClientSecret())
                .anyMatch(value -> value != null && value.contains("${secret:"));
    }

    /**
     * A credential from the store, as headers-ready material. A missing, disabled or not-yet-authorised one
     * is final (a person has to act); a store that cannot be reached is retried.
     */
    private ResolvedAuth stored(String name, List<String> accepts) {
        var resolver = credentials.get();
        if (resolver == null) {
            throw new TaskFailure("HTTP_CREDENTIAL", "credential '" + name + "' cannot be resolved: no credential store"
                    + " is configured (add integration-credentials beside the engine, or set"
                    + " workflow.http.credentials.engine-url on a standalone worker)", false);
        }
        io.mateu.workflow.worker.api.credentials.CredentialAccess access;
        try {
            access = resolver.access(name);
        } catch (io.mateu.workflow.worker.api.credentials.CredentialUnavailableException e) {
            throw new TaskFailure("HTTP_CREDENTIAL", e.getMessage(), e.retryable());
        }
        if (!java.util.Set.of("basic", "bearer", "api-key").contains(access.type())) {
            throw new TaskFailure("HTTP_CREDENTIAL", "credential '" + name + "' came back as '" + access.type()
                    + "', which is not headers-ready material (basic, bearer, api-key)", false);
        }
        if (!accepts.isEmpty() && !accepts.contains(access.type())) {
            // A connector says which credential types its API takes: an api-key sent to an OAuth2 API is refused here
            // rather than by the API, and the operator sees which credential is the wrong kind.
            throw new TaskFailure("HTTP_CREDENTIAL", "credential '" + name + "' is " + access.type()
                    + " material, but this call accepts " + accepts, false);
        }
        var profile = new HttpWorkerProperties.AuthProfile();
        profile.setType(access.type());
        profile.setUsername(access.username());
        profile.setPassword(access.password());
        profile.setToken(access.token());
        if (access.header() != null) {
            profile.setHeader(access.header());
        }
        profile.setValue(access.value());
        if (access.in() != null) {
            profile.setIn(access.in());
        }
        return new ResolvedAuth("credential:" + name, profile, false, access);
    }

    private ResolvedAuth profile(String name) {
        var profile = properties.getAuth().get(name);
        if (profile == null) {
            throw new TaskFailure("HTTP_CONFIG", "auth profile '" + name + "' is not configured (workflow.http.auth."
                    + name + ")", false);
        }
        return new ResolvedAuth(name, profile, false);
    }

    /** An auth profile, applied with its secrets resolved at the moment of the call. */
    final class ResolvedAuth {
        private final String name;
        private final HttpWorkerProperties.AuthProfile profile;
        /** An inline block from the definition: its token endpoint is untrusted, like a URL. */
        private final boolean fromDefinition;
        /** A credential from the store: its values are the material itself, never {@code ${secret:…}} references. */
        private final io.mateu.workflow.worker.api.credentials.CredentialAccess stored;
        /** The task the call is made for: an on-behalf-of token is the user's of its process. */
        private TaskContext context;

        ResolvedAuth(String name, HttpWorkerProperties.AuthProfile profile, boolean fromDefinition) {
            this(name, profile, fromDefinition, null);
        }

        ResolvedAuth(String name, HttpWorkerProperties.AuthProfile profile, boolean fromDefinition,
                     io.mateu.workflow.worker.api.credentials.CredentialAccess stored) {
            this.name = name;
            this.profile = profile;
            this.fromDefinition = fromDefinition;
            this.stored = stored;
        }

        /** A configured value through the secret resolver; a stored credential's value as it is. */
        private String secret(String value) {
            return stored != null ? value : secrets.resolve(value);
        }

        String name() {
            return name;
        }

        /** The process's user's token for the profile's audience: HTTP_NO_INITIATOR when it runs for nobody. */
        private String onBehalfOf() {
            if (profile.getAudience() == null || profile.getAudience().isBlank()) {
                throw new TaskFailure("HTTP_CONFIG", "auth '" + name + "' is on-behalf-of without an audience", false);
            }
            if (context == null) {
                throw new TaskFailure("HTTP_CONFIG", "on-behalf-of needs the task's context", false);
            }
            var scopes = profile.getScope() == null || profile.getScope().isBlank() ? new String[0]
                    : profile.getScope().trim().split("\\s+");
            try {
                return context.tokenFor(profile.getAudience(), scopes);
            } catch (io.mateu.workflow.worker.api.TaskTokens.NoInitiatorException e) {
                throw new TaskFailure("HTTP_NO_INITIATOR", e.getMessage(), false);
            } catch (io.mateu.workflow.security.signing.TokenExchanger.TokenExchangeException e) {
                // Unreachable or a 5xx: worth a retry; a refusal is not.
                throw new TaskFailure("HTTP_TOKEN_EXCHANGE", e.getMessage(), e.status() == 0 || e.status() >= 500);
            } catch (IllegalStateException | UnsupportedOperationException e) {
                throw new TaskFailure("HTTP_CONFIG", e.getMessage(), false);
            }
        }

        HttpWorkerProperties.AuthProfile profile() {
            return profile;
        }

        URI apply(Map<String, String> headers, URI uri) throws IOException {
            try {
                switch (profile.getType() == null ? "none" : profile.getType()) {
                    case "none" -> { }
                    case "basic" -> headers.put("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString(
                            (secret(profile.getUsername()) + ":" + secret(profile.getPassword()))
                                    .getBytes(StandardCharsets.UTF_8)));
                    case "bearer" -> headers.put("Authorization", "Bearer " + secret(profile.getToken()));
                    case "api-key" -> {
                        var value = secret(profile.getValue());
                        if ("query".equals(profile.getIn())) {
                            var separator = uri.getRawQuery() == null ? "?" : "&";
                            return URI.create(uri + separator + URLEncoder.encode(profile.getHeader(), StandardCharsets.UTF_8)
                                    + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
                        }
                        headers.put(profile.getHeader(), value);
                    }
                    case "oauth2-client-credentials" -> headers.put("Authorization", "Bearer " + tokens.token(name,
                            profile.getTokenUri(), secret(profile.getClientId()),
                            secret(profile.getClientSecret()), profile.getScope(),
                            fromDefinition ? hostGuard : null));
                    case "on-behalf-of" -> headers.put("Authorization", "Bearer " + onBehalfOf());
                    default -> throw new TaskFailure("HTTP_CONFIG", "unknown auth type '" + profile.getType() + "'", false);
                }
            } catch (SecretResolver.MissingSecretException e) {
                throw new TaskFailure("HTTP_CONFIG", e.getMessage(), false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while fetching a token", e);
            }
            return uri;
        }
    }

    private HttpClient clientFor(String connectionName, HttpWorkerProperties.Connection connection) {
        var key = connectionName == null ? "" : connectionName;
        var connectTimeout = connection == null ? properties.getConnectTimeout() : connection.getConnectTimeout();
        return clients.computeIfAbsent(key, k -> HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    private static boolean isSuccess(int status, JsonNode successStatus) {
        if (successStatus.isArray() && !successStatus.isEmpty()) {
            for (var code : successStatus) {
                if (code.asInt() == status) return true;
            }
            return false;
        }
        return status / 100 == 2;
    }

    /** {@code io}: any failure without an answer. {@code connect}: only one that left the request unsent. */
    private static boolean retryable(IOException failure, Sending sending, List<String> retryOn) {
        return retryOn.contains("io") || (retryOn.contains("connect") && sending.unsent(failure));
    }

    static boolean retryable(int status, List<String> retryOn) {
        return retryOn.contains(String.valueOf(status))
                || (status / 100 == 5 && retryOn.contains("5xx"))
                || (status / 100 == 4 && retryOn.contains("4xx"));
    }

    private static TaskFailure failure(String code, String reason, boolean retryable) {
        return new TaskFailure(code, reason, retryable);
    }

    /** What output and error rules read: {@code {status, headers, body}}, the body parsed when it is JSON. */
    private static Map<String, Object> responseContext(int status, Map<String, List<String>> headers, String body) {
        return new Response(status, headers, body).context();
    }

    private Map<String, Object> outputs(JsonNode output, Map<String, Object> context) {
        var result = new LinkedHashMap<String, Object>();
        if (!output.isObject()) {
            return result;
        }
        output.properties().forEach(entry -> {
            try {
                result.put(entry.getKey(), Templates.render("${" + entry.getValue().asText() + "}", context));
            } catch (Templates.TemplateException e) {
                throw new TaskFailure("HTTP_OUTPUT", "output '" + entry.getKey() + "': " + e.getMessage(), false);
            }
        });
        return result;
    }

    static Object parsed(String body) {
        var trimmed = body == null ? "" : body.strip();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                return WholeJson.read(trimmed);
            } catch (IOException notJson) {
                return body;
            }
        }
        return body;
    }

    private static String text(JsonNode node, String field) {
        var value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    /** The value a trial shows instead of a credential. */
    static final String REDACTED = "••••";

    /**
     * The headers as sent, for a trial run to show: every header the auth step added or changed, and every
     * header whose name says it carries a credential, redacted.
     */
    static Map<String, String> redactedHeaders(Map<String, String> sent, Map<String, String> beforeAuth) {
        var shown = new LinkedHashMap<String, String>();
        sent.forEach((name, value) -> shown.put(name,
                !java.util.Objects.equals(beforeAuth.get(name), value) || sensitiveHeader(name) ? REDACTED : value));
        return shown;
    }

    static boolean sensitiveHeader(String name) {
        var lower = name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
        return lower.equals("authorization") || lower.equals("proxy-authorization") || lower.equals("cookie")
                || lower.contains("api-key") || lower.contains("apikey") || lower.contains("token")
                || lower.contains("secret") || lower.contains("password") || lower.contains("signature");
    }

    /** The response as received, for a trial run to show: status, headers (no cookies) and the body, parsed when JSON. */
    private static Map<String, Object> observedResponse(int status, Map<String, List<String>> headers, String body) {
        var shown = new LinkedHashMap<String, Object>();
        shown.put("status", status);
        var flat = new LinkedHashMap<String, String>();
        headers.forEach((name, values) -> {
            if (name != null && !name.startsWith(":")) {
                flat.put(name.toLowerCase(java.util.Locale.ROOT), name.equalsIgnoreCase("set-cookie") || sensitiveHeader(name)
                        ? REDACTED : values.isEmpty() ? null : values.getFirst());
            }
        });
        shown.put("headers", flat);
        shown.put("body", parsed(body));
        return shown;
    }

    /** The URL for logs and reasons, without its query string (which may carry personal data or keys). */
    static String redacted(URI uri) {
        var text = uri.toString();
        var q = text.indexOf('?');
        return q < 0 ? text : text.substring(0, q) + "?…";
    }
}
