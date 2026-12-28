package io.mateu.workflow.worker.remote.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.worker.FailureMarkers;
import io.mateu.workflow.worker.remote.RemoteTask;
import io.mateu.workflow.worker.remote.RemoteTaskTransport;
import io.mateu.workflow.worker.remote.RemoteTransportException;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The engine's worker API over HTTP long-polling ({@code /workflow/api/workers}, see the "HTTP worker API"
 * reference): {@code activate} to lease tasks, {@code complete}/{@code fail} to answer with the attempt,
 * {@code heartbeat} to extend a lease and learn of a cancellation, and — while a task runs (2.50) —
 * {@code log}, {@code resources} and {@code variables}. JDK {@link HttpClient}, no other
 * dependency.
 *
 * <p>Every request carries the configured extra headers (a gateway's own credential, e.g. a proxy key)
 * and the API key in its header ({@code X-Api-Key} by default). Status mapping: 2xx done; 404 and 409 the
 * task is gone (answered, cancelled, re-leased, a newer attempt) — {@link ReplyOutcome#GONE}; 408, 429 and
 * 5xx (and a network error) retryable, honouring {@code Retry-After}; any other 4xx (a wrong key, a gateway
 * that refuses the request) not retryable — and 400, 413 and 422 marked
 * {@link RemoteTransportException#invalid() invalid}: it is what the call carries that is refused, so
 * {@code RemoteWorker} fails the task instead of leaving it to be delivered again.
 */
public final class HttpLongPollTransport implements RemoteTaskTransport {

    /** Headers the JDK client sets itself and refuses from callers. */
    private static final Set<String> RESTRICTED = Set.of("connection", "content-length", "expect", "host", "upgrade");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_DETAIL = 300;

    /** How to reach the engine. */
    public record Config(URI url, String apiPath, String apiKey, String apiKeyHeader, Map<String, String> headers,
                         String workerId, Duration connectTimeout, Duration requestTimeout) {

        public Config {
            if (url == null || url.getScheme() == null || url.getHost() == null) {
                throw new IllegalArgumentException("eventconductor.worker.remote.url must be an absolute http(s) URL "
                        + "of the engine, e.g. http://localhost:8080 — got '" + url + "'");
            }
            var scheme = url.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new IllegalArgumentException("eventconductor.worker.remote.url must be http or https: " + url);
            }
            apiPath = apiPath == null || apiPath.isBlank() ? "/workflow/api/workers" : apiPath.trim();
            apiKeyHeader = apiKeyHeader == null || apiKeyHeader.isBlank() ? "X-Api-Key" : apiKeyHeader.trim();
            headers = headers == null ? Map.of() : Map.copyOf(headers);
            for (var name : headers.keySet()) {
                if (RESTRICTED.contains(name.toLowerCase(Locale.ROOT))) {
                    throw new IllegalArgumentException("eventconductor.worker.remote.headers." + name
                            + " cannot be set: the HTTP client manages it");
                }
            }
            connectTimeout = connectTimeout == null ? Duration.ofSeconds(10) : connectTimeout;
            requestTimeout = requestTimeout == null ? Duration.ofSeconds(30) : requestTimeout;
        }
    }

    /** An engine that does not answer must not hold up a worker that is stopping: its tasks have their leases. */
    private static final Duration STOP_WITHIN = Duration.ofSeconds(5);

    private final Config config;
    private final String base;
    private final HttpClient client;

    public HttpLongPollTransport(Config config) {
        this(config, HttpClient.newBuilder().connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    HttpLongPollTransport(Config config, HttpClient client) {
        this.config = config;
        var root = config.url().toString().replaceAll("/+$", "");
        var path = config.apiPath().startsWith("/") ? config.apiPath() : "/" + config.apiPath();
        this.base = root + path.replaceAll("/+$", "");
        this.client = client;
    }

    @Override
    public List<RemoteTask> receive(List<String> topics, int max, Duration lease, Duration wait)
            throws RemoteTransportException, InterruptedException {
        var body = JSON.createObjectNode();
        body.put("workerId", config.workerId());
        var array = body.putArray("topics");
        topics.forEach(array::add);
        body.put("maxTasks", max);
        body.put("leaseMs", lease.toMillis());
        body.put("waitMs", wait.toMillis());
        // The engine holds the request up to waitMs (capped by its max-wait): give it that plus a margin.
        var response = send("/activate", body, wait.plus(config.requestTimeout()));
        if (response.statusCode() / 100 != 2) {
            throw refused("activate", response);
        }
        var tasks = new ArrayList<RemoteTask>();
        for (var node : read(response).path("tasks")) {
            tasks.add(toTask(node));
        }
        return tasks;
    }

    @Override
    public void deactivate() throws RemoteTransportException {
        deactivate(stopWithin());
    }

    /** What stopping may wait for the engine: {@link #STOP_WITHIN}, or a request's timeout when that is shorter. */
    Duration stopWithin() {
        return config.requestTimeout().compareTo(STOP_WITHIN) < 0 ? config.requestTimeout() : STOP_WITHIN;
    }

    void deactivate(Duration within) throws RemoteTransportException {
        var body = JSON.createObjectNode();
        body.put("workerId", config.workerId());
        expectOk("deactivate", post("/deactivate", body, within));
    }

    @Override
    public void release(RemoteTask task) throws RemoteTransportException {
        release(task, stopWithin());
    }

    void release(RemoteTask task, Duration within) throws RemoteTransportException {
        var body = JSON.createObjectNode();
        body.put("leaseToken", task.leaseToken());
        expectOk("release", post("/tasks/" + encode(task.id()) + "/release", body, within));
    }

    private void expectOk(String what, HttpResponse<String> response) throws RemoteTransportException {
        if (response.statusCode() / 100 != 2) {
            throw refused(what, response);
        }
    }

    @Override
    public ReplyOutcome complete(RemoteTask task, List<Variable> variables) throws RemoteTransportException {
        var body = JSON.createObjectNode();
        putHold(body, task);
        var out = body.putObject("variables");
        for (var variable : variables == null ? List.<Variable>of() : variables) {
            if (variable != null && variable.name() != null) {
                out.put(variable.name(), variable.value());
            }
        }
        return reply("/tasks/" + encode(task.id()) + "/complete", body);
    }

    @Override
    public ReplyOutcome fail(RemoteTask task, String reason) throws RemoteTransportException {
        var body = JSON.createObjectNode();
        putHold(body, task);
        // The dispatcher's reason is already "<code>: <message>"; the engine logs a code with no message as is,
        // so the process reads the same reason as from a Kafka or embedded worker. The final marker becomes the
        // protocol's retryable flag (the engine puts it back on its side).
        var retryable = !FailureMarkers.isNonRetryable(reason);
        var text = retryable || reason == null ? reason : reason.substring(FailureMarkers.NON_RETRYABLE.length());
        body.put("code", text == null || text.isBlank() ? "ERROR" : text);
        body.put("retryable", retryable);
        return reply("/tasks/" + encode(task.id()) + "/fail", body);
    }

    @Override
    public ReplyOutcome log(RemoteTask task, MessageType type, String message) throws RemoteTransportException {
        var body = JSON.createObjectNode();
        putHold(body, task);
        body.put("level", (type == null ? MessageType.Info : type).name());
        body.put("message", message);
        return reply("/tasks/" + encode(task.id()) + "/log", body);
    }

    @Override
    public ReplyOutcome resource(RemoteTask task, String name, String url) throws RemoteTransportException {
        var body = JSON.createObjectNode();
        putHold(body, task);
        body.put("name", name);
        body.put("url", url);
        return reply("/tasks/" + encode(task.id()) + "/resources", body);
    }

    @Override
    public ReplyOutcome variables(RemoteTask task, List<Variable> variables) throws RemoteTransportException {
        var body = JSON.createObjectNode();
        putHold(body, task);
        var out = body.putObject("variables");
        for (var variable : variables == null ? List.<Variable>of() : variables) {
            if (variable != null && variable.name() != null) {
                out.put(variable.name(), variable.value());
            }
        }
        return reply("/tasks/" + encode(task.id()) + "/variables", body);
    }

    @Override
    public LeaseStatus extend(RemoteTask task, Duration extension) throws RemoteTransportException {
        var body = JSON.createObjectNode();
        body.put("leaseToken", task.leaseToken());
        body.put("extendMs", extension.toMillis());
        var response = post("/tasks/" + encode(task.id()) + "/heartbeat", body, config.requestTimeout());
        var status = response.statusCode();
        if (status / 100 == 2) {
            return read(response).path("cancelled").asBoolean(false) ? LeaseStatus.CANCELLED : LeaseStatus.ACTIVE;
        }
        if (status == 409 && "CANCELLED".equals(read(response).path("reason").asText(null))) {
            return LeaseStatus.CANCELLED;
        }
        if (status == 404 || status == 409) {
            return LeaseStatus.LOST;
        }
        throw refused("heartbeat", response);
    }

    @Override
    public String describe() {
        return "HTTP long-polling to " + base;
    }

    // -- the calls ---------------------------------------------------------------------------------------

    private ReplyOutcome reply(String path, ObjectNode body) throws RemoteTransportException {
        var response = post(path, body, config.requestTimeout());
        var status = response.statusCode();
        if (status / 100 == 2) {
            return ReplyOutcome.ACCEPTED;
        }
        if (status == 404 || status == 409) {
            return ReplyOutcome.GONE;
        }
        throw refused("reply", response);
    }

    private HttpResponse<String> post(String path, ObjectNode body, Duration timeout) throws RemoteTransportException {
        try {
            return send(path, body, timeout);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RemoteTransportException("interrupted", false, null, 0, e);
        }
    }

    private HttpResponse<String> send(String path, ObjectNode body, Duration timeout)
            throws RemoteTransportException, InterruptedException {
        var request = request(path, body, timeout);
        var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            // The request's own timeout ends with the answer's headers: this one covers its body too.
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new RemoteTransportException("no complete answer within " + timeout.toMillis() + " ms", true, null, 0, e);
        } catch (ExecutionException | CancellationException e) {
            var cause = e.getCause() == null ? e : e.getCause();
            throw new RemoteTransportException(describeIo(cause), true, null, 0, cause);
        }
    }

    HttpRequest request(String path, ObjectNode body, Duration timeout) {
        var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout);
        config.headers().forEach(builder::header);
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            builder.header(config.apiKeyHeader(), config.apiKey());
        }
        builder.header("Content-Type", "application/json").header("Accept", "application/json");
        try {
            return builder.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String describeIo(Throwable cause) {
        var message = cause.getMessage();
        var kind = cause.getClass().getSimpleName();
        return message == null || message.isBlank() ? kind : kind + ": " + message;
    }

    private RemoteTransportException refused(String what, HttpResponse<String> response) {
        var status = response.statusCode();
        var retryable = status == 408 || status == 429 || status >= 500;
        var detail = detailOf(response);
        var hint = status == 401 || status == 403
                ? " (check eventconductor.worker.remote.api-key, api-key-header and headers.*)" : "";
        var message = "the engine answered " + what + " with HTTP " + status + (detail.isEmpty() ? "" : ": " + detail)
                + hint;
        if (status == 400 || status == 413 || status == 422) {
            // The request itself is refused: malformed, too large, or carrying more than the engine accepts.
            return RemoteTransportException.invalid(message, status);
        }
        return new RemoteTransportException(message, retryable, retryAfter(response), status, null);
    }

    private static String detailOf(HttpResponse<String> response) {
        var body = response.body() == null ? "" : response.body().strip();
        if (body.isEmpty()) {
            return "";
        }
        var json = read(body);
        if (json.isObject()) {
            var parts = new ArrayList<String>();
            for (var field : List.of("reason", "detail", "error", "message", "title")) {
                var value = json.path(field);
                if (value.isTextual() && !value.asText().isBlank() && !parts.contains(value.asText())) {
                    parts.add(value.asText());
                }
            }
            if (!parts.isEmpty()) {
                return truncate(String.join(" — ", parts));
            }
        }
        return truncate(body);
    }

    private static String truncate(String text) {
        var oneLine = text.replaceAll("\\s+", " ");
        return oneLine.length() <= MAX_DETAIL ? oneLine : oneLine.substring(0, MAX_DETAIL) + "…";
    }

    private static Duration retryAfter(HttpResponse<?> response) {
        return response.headers().firstValue("Retry-After").map(value -> {
            try {
                var seconds = Long.parseLong(value.trim());
                return seconds < 0 ? null : Duration.ofSeconds(Math.min(seconds, 300));
            } catch (NumberFormatException e) {
                return null;
            }
        }).orElse(null);
    }

    private static JsonNode read(HttpResponse<String> response) {
        return read(response.body());
    }

    private static JsonNode read(String body) {
        if (body == null || body.isBlank()) {
            return JSON.missingNode();
        }
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            return JSON.missingNode();
        }
    }

    /** Which hold of the task a reply comes from: its lease (2.55) and its attempt. */
    private static void putHold(ObjectNode body, RemoteTask task) {
        if (task.leaseToken() != null) {
            body.put("leaseToken", task.leaseToken());
        }
        if (task.attempt() == null) {
            body.putNull("attempt");
        } else {
            body.put("attempt", task.attempt());
        }
    }

    private static String encode(String id) {
        return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static RemoteTask toTask(JsonNode node) {
        var variables = new ArrayList<Variable>();
        var vars = node.path("variables");
        if (vars.isObject()) {
            vars.properties().forEach(field -> {
                var value = field.getValue();
                variables.add(new Variable(field.getKey(), value == null || value.isNull() ? null
                        : value.isTextual() ? value.asText() : value.toString()));
            });
        }
        return new RemoteTask(
                node.path("id").asText(),
                text(node, "processId"),
                text(node, "workflowDefinitionId"),
                text(node, "stepId"),
                text(node, "taskId"),
                text(node, "topic"),
                variables,
                node.hasNonNull("attempt") ? node.get("attempt").asInt() : null,
                node.path("delivery").asInt(1),
                text(node, "leaseToken"),
                text(node, "deadline"),
                initiatorOf(node.get("initiator")),
                text(node, "assertion"),
                text(node, "initiatorToken"));
    }

    /** The task's initiator as the engine sent it; null when absent or unreadable (an unreadable one is nobody). */
    static io.mateu.workflow.security.Initiator initiatorOf(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        return io.mateu.workflow.security.Initiator.fromJson(node.toString());
    }

    private static String text(JsonNode node, String field) {
        var value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }
}
