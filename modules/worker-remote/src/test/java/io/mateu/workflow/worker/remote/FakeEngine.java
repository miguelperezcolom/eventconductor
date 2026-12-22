package io.mateu.workflow.worker.remote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * The engine's worker API ({@code /workflow/api/workers}) in memory, on a JDK {@link HttpServer}: enough of
 * the protocol — leases, attempts, heartbeats, cancellation, retry-after — to drive the HTTP transport and the
 * worker loop over a real socket. Every request is recorded; any endpoint can be overridden.
 */
public final class FakeEngine implements AutoCloseable {

    public static final ObjectMapper JSON = new ObjectMapper();

    public record Request(String method, String path, Map<String, List<String>> headers, JsonNode body) {
        public String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().get(0)).findFirst().orElse(null);
        }
    }

    public record Answer(int status, String body, Map<String, String> headers) {
        public static Answer of(int status, String body) {
            return new Answer(status, body, Map.of());
        }
    }

    public static final class Task {
        public final String id;
        public final String topic;
        public final Map<String, Object> variables;
        public volatile int attempt = 1;
        public volatile int delivery;
        public volatile String leaseToken;
        public volatile boolean leased;
        public volatile boolean cancelled;

        Task(String id, String topic, Map<String, Object> variables) {
            this.id = id;
            this.topic = topic;
            this.variables = variables;
        }
    }

    private int port;
    private HttpServer server;
    private final Deque<Task> queue = new ArrayDeque<>();
    public final Map<String, Task> tasks = new ConcurrentHashMap<>();
    public final List<Request> requests = new CopyOnWriteArrayList<>();
    public final Map<String, JsonNode> completed = new ConcurrentHashMap<>();
    public final Map<String, JsonNode> failed = new ConcurrentHashMap<>();
    /** Mid-task reports ({@code log}, {@code resources}, {@code variables}) in the order they arrived. */
    public final List<Report> reported = new CopyOnWriteArrayList<>();

    public record Report(String endpoint, String taskId, JsonNode body) {
    }
    /** Overrides by endpoint ({@code activate}, {@code complete}, {@code fail}, {@code heartbeat}); null = default. */
    public final Map<String, Function<Request, Answer>> overrides = new ConcurrentHashMap<>();

    /** On a port the system picks when it binds: no gap in which another test can take it. */
    public FakeEngine() {
        this(0);
    }

    public FakeEngine(int port) {
        this.port = port;
    }

    /**
     * A port free a moment ago. Another test may take it before it is used, so only for a port that has to be known
     * before the engine starts (a restart on the same port); for "nothing listens here" use {@link #closedPort()}.
     */
    public static int freePort() {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A port nothing listens on: 1 (tcpmux), refused on any machine that runs these tests. */
    public static int closedPort() {
        return 1;
    }

    public FakeEngine start() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            port = server.getAddress().getPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
        return this;
    }

    public String url() {
        return "http://127.0.0.1:" + port;
    }

    public int port() {
        return port;
    }

    @Override
    public void close() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    public synchronized Task enqueue(String topic, Map<String, Object> variables) {
        var task = new Task(UUID.randomUUID().toString(), topic, variables);
        tasks.put(task.id, task);
        queue.add(task);
        notifyAll();
        return task;
    }

    /** Flags a task cancelled: its next heartbeat says so, and a reply is refused with 409 CANCELLED. */
    public void cancel(String id) {
        tasks.get(id).cancelled = true;
    }

    public List<Request> requestsTo(String endpoint) {
        return requests.stream().filter(r -> r.path.endsWith("/" + endpoint)).toList();
    }

    private void handle(HttpExchange exchange) throws IOException {
        var path = exchange.getRequestURI().getPath();
        JsonNode body;
        try (var in = exchange.getRequestBody()) {
            var text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            body = text.isBlank() ? JSON.nullNode() : JSON.readTree(text);
        }
        var request = new Request(exchange.getRequestMethod(), path, Map.copyOf(exchange.getRequestHeaders()), body);
        requests.add(request);
        var endpoint = path.substring(path.lastIndexOf('/') + 1);
        Answer answer;
        try {
            var override = overrides.get(endpoint);
            answer = override != null ? override.apply(request) : answer(endpoint, path, body);
            if (answer == null) {
                answer = answer(endpoint, path, body);
            }
        } catch (RuntimeException e) {
            answer = Answer.of(500, "{\"detail\":\"" + e + "\"}");
        }
        var bytes = answer.body == null ? new byte[0] : answer.body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        answer.headers.forEach((k, v) -> exchange.getResponseHeaders().add(k, v));
        exchange.sendResponseHeaders(answer.status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
        exchange.close();
    }

    private Answer answer(String endpoint, String path, JsonNode body) {
        if (!path.startsWith("/workflow/api/workers/")) {
            return Answer.of(404, "{\"detail\":\"no such path\"}");
        }
        return switch (endpoint) {
            case "activate" -> activate(body);
            case "complete", "fail" -> reply(endpoint, idOf(path), body);
            case "heartbeat" -> heartbeat(idOf(path), body);
            case "log", "resources", "variables" -> report(endpoint, idOf(path), body);
            case "deactivate" -> Answer.of(200, "{\"ended\":0}");
            case "release" -> Answer.of(204, "");
            default -> Answer.of(404, "{}");
        };
    }

    private static String idOf(String path) {
        var parts = path.split("/");
        return parts[parts.length - 2];
    }

    private Answer activate(JsonNode body) {
        var max = body.path("maxTasks").asInt(1);
        var waitMs = body.path("waitMs").asLong(0);
        var topics = new ArrayList<String>();
        body.path("topics").forEach(t -> topics.add(t.asText()));
        var deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs);
        var handed = new ArrayList<Task>();
        synchronized (this) {
            while (true) {
                for (var it = queue.iterator(); it.hasNext() && handed.size() < max; ) {
                    var task = it.next();
                    if (topics.contains(task.topic)) {
                        it.remove();
                        handed.add(task);
                    }
                }
                var left = deadline - System.nanoTime();
                if (!handed.isEmpty() || left <= 0) {
                    break;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(this, left);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
        var answer = JSON.createObjectNode();
        var array = answer.putArray("tasks");
        for (var task : handed) {
            task.delivery++;
            task.leased = true;
            task.leaseToken = UUID.randomUUID().toString();
            ObjectNode node = array.addObject();
            node.put("id", task.id).put("processId", "p-" + task.id).put("workflowDefinitionId", "wf")
                    .put("stepId", "step").putNull("taskId").put("topic", task.topic)
                    .put("attempt", task.attempt).put("delivery", task.delivery).put("leaseToken", task.leaseToken)
                    .put("deadline", "2099-01-01T00:00:00Z");
            node.set("variables", JSON.valueToTree(task.variables));
        }
        return Answer.of(200, answer.toString());
    }

    private Answer reply(String endpoint, String id, JsonNode body) {
        var task = tasks.get(id);
        if (task == null) {
            return Answer.of(404, "{\"reason\":\"NOT_FOUND\"}");
        }
        if (task.cancelled) {
            return Answer.of(409, "{\"reason\":\"CANCELLED\"}");
        }
        if (body.path("attempt").asInt(-1) != task.attempt) {
            return Answer.of(409, "{\"reason\":\"STALE_ATTEMPT\"}");
        }
        tasks.remove(id);
        (endpoint.equals("complete") ? completed : failed).put(id, body);
        return Answer.of(204, null);
    }

    /** A mid-task report: checked like a reply, but the task stays the worker's. */
    private Answer report(String endpoint, String id, JsonNode body) {
        var task = tasks.get(id);
        if (task == null) {
            return Answer.of(404, "{\"reason\":\"NOT_FOUND\"}");
        }
        if (task.cancelled) {
            return Answer.of(409, "{\"reason\":\"CANCELLED\"}");
        }
        if (body.path("attempt").asInt(-1) != task.attempt) {
            return Answer.of(409, "{\"reason\":\"STALE_ATTEMPT\"}");
        }
        reported.add(new Report(endpoint, id, body));
        return Answer.of(204, null);
    }

    private Answer heartbeat(String id, JsonNode body) {
        var task = tasks.get(id);
        if (task == null) {
            return Answer.of(404, "{\"reason\":\"NOT_FOUND\"}");
        }
        if (task.cancelled) {
            tasks.remove(id);
            return Answer.of(200, "{\"cancelled\":true,\"deadline\":null}");
        }
        if (!body.path("leaseToken").asText("").equals(task.leaseToken)) {
            return Answer.of(409, "{\"reason\":\"LEASE_LOST\"}");
        }
        return Answer.of(200, "{\"cancelled\":false,\"deadline\":\"2099-01-01T00:00:00Z\"}");
    }
}
