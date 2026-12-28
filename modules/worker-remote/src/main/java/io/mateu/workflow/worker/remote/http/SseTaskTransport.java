package io.mateu.workflow.worker.remote.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.worker.remote.RemoteTask;
import io.mateu.workflow.worker.remote.RemoteTaskTransport;
import io.mateu.workflow.worker.remote.RemoteTransportException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tasks pushed by the engine over Server-Sent Events ({@code GET /workflow/api/workers/stream}, 2.50) instead
 * of long-polled; replies, heartbeats and failures go over the ordinary HTTP endpoints, through the
 * {@link HttpLongPollTransport} it wraps. {@code eventconductor.worker.remote.delivery=sse}.
 *
 * <p><b>Credit.</b> {@link #receive} is the worker asking for its free slots. With no task buffered and no
 * stream (or a stream granted fewer tasks than the worker now has room for) it opens one with
 * {@code maxTasks} = those free slots; the engine then never holds more than that many of the stream's tasks
 * unanswered, so the worker is pushed only what it can start. Tasks pushed while the worker is busy wait in a
 * buffer and are handed out, at most {@code max} at a time, by the next {@link #receive}.
 *
 * <p><b>Stopping.</b> {@link #deactivate} has the engine end the stream, and gives back what it pushed and nobody
 * received. An engine that does not end it is hung up on after a second, and one that does not answer has five
 * seconds for all of it: the tasks are then left to their leases. {@link #start} makes it ready to be used again.
 *
 * <p><b>Connection.</b> Same URL, extra headers ({@code headers.*}) and API key header as the HTTP transport,
 * on the JDK {@link HttpClient}. A stream the engine ends (its {@code max-duration}, a redeploy) is reopened
 * on the next {@link #receive}; a stream that fails, or stays silent for three of the engine's keepalives, is
 * reported as a retryable {@link RemoteTransportException}, so {@code RemoteWorker} reconnects with its usual
 * back-off and logging. Tasks the stream had already pushed keep their leases: they are run and answered.
 */
public final class SseTaskTransport implements RemoteTaskTransport {

    private static final Logger log = LoggerFactory.getLogger(SseTaskTransport.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration DEFAULT_IDLE = Duration.ofSeconds(60);
    private static final Duration MIN_IDLE = Duration.ofSeconds(5);
    /** A stream the engine ends sooner than this after opening is treated as a failure (back-off). */
    private static final Duration MIN_LIFETIME = Duration.ofSeconds(1);
    /** How often a receive that waits looks at whether its stream is still alive. */
    private static final long SLICE_MS = 200;
    /** How long the engine has to end the stream of a worker that is stopping. */
    private static final Duration LAST_EVENTS = Duration.ofSeconds(1);

    private final HttpLongPollTransport.Config config;
    private final HttpLongPollTransport replies;
    private final HttpClient client;
    private final String streamUrl;
    private final LinkedBlockingQueue<RemoteTask> buffer = new LinkedBlockingQueue<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final Object lock = new Object();
    private volatile Connection connection;
    private volatile boolean closed;
    private volatile boolean stopping;

    public SseTaskTransport(HttpLongPollTransport.Config config) {
        this(config, HttpClient.newBuilder().connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    SseTaskTransport(HttpLongPollTransport.Config config, HttpClient client) {
        this.config = config;
        this.client = client;
        this.replies = new HttpLongPollTransport(config, client);
        var root = config.url().toString().replaceAll("/+$", "");
        var path = config.apiPath().startsWith("/") ? config.apiPath() : "/" + config.apiPath();
        this.streamUrl = root + path.replaceAll("/+$", "") + "/stream";
    }

    @Override
    public void start(CancellationListener cancellations) {
        synchronized (lock) {
            // Stopped and started again: nothing of the last run is left but the flags.
            connection = null;
            closed = false;
            stopping = false;
        }
        replies.start(cancellations);
    }

    @Override
    public List<RemoteTask> receive(List<String> topics, int max, Duration lease, Duration wait)
            throws RemoteTransportException, InterruptedException {
        if (max <= 0 || stopping) {
            return List.of();
        }
        var ready = take(max);
        if (!ready.isEmpty()) {
            return ready;
        }
        var stream = ensureOpen(topics, max, lease);
        var deadline = System.nanoTime() + Math.max(0, wait.toNanos());
        while (true) {
            var remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            var first = buffer.poll(Math.max(0, Math.min(SLICE_MS, remaining)), TimeUnit.MILLISECONDS);
            if (first != null) {
                var tasks = new ArrayList<RemoteTask>(max);
                tasks.add(first);
                buffer.drainTo(tasks, max - 1);
                return tasks;
            }
            if (stopping) {
                return List.of();
            }
            if (stream.idleFor() > stream.idleTimeout.toNanos()) {
                stream.fail(new IOException("no event for " + stream.idleTimeout + " (keepalives stopped)"));
            }
            if (stream.ended) {
                reportEnd(stream);
                return List.of(); // ended by the engine: the next receive reopens it
            }
            if (remaining <= 0) {
                return List.of();
            }
        }
    }

    /**
     * Says, once, how a stream ended badly: broken, or ended right after it opened (something in the way —
     * a proxy, a node going down), so the worker backs off instead of reconnecting in a loop.
     */
    private void reportEnd(Connection stream) throws RemoteTransportException {
        if (closed || stream.reported) {
            return;
        }
        stream.reported = true;
        if (stream.failure != null) {
            throw new RemoteTransportException("the task stream broke: " + describeIo(stream.failure), true, null, 0,
                    stream.failure);
        }
        if (stream.lifetime() < MIN_LIFETIME.toNanos()) {
            throw new RemoteTransportException("the engine ended the task stream right after opening it", true);
        }
    }

    private List<RemoteTask> take(int max) {
        var tasks = new ArrayList<RemoteTask>();
        buffer.drainTo(tasks, max);
        return tasks;
    }

    /** The open stream, or a new one granted {@code max} tasks when there is none or it was granted fewer. */
    private Connection ensureOpen(List<String> topics, int max, Duration lease)
            throws RemoteTransportException, InterruptedException {
        synchronized (lock) {
            if (closed) {
                throw new RemoteTransportException("the transport is closed", false);
            }
            var current = connection;
            if (current != null && !current.ended && current.maxTasks >= max) {
                return current;
            }
            if (current != null && current.ended) {
                reportEnd(current);
            } else if (current != null) {
                current.close(); // granted fewer than the worker has room for now (or over): reopen with more
            }
            var opened = open(topics, max, lease);
            connection = opened;
            return opened;
        }
    }

    private Connection open(List<String> topics, int max, Duration lease)
            throws RemoteTransportException, InterruptedException {
        var url = streamUrl + "?workerId=" + encode(config.workerId())
                + "&topics=" + encode(String.join(",", topics))
                + "&maxTasks=" + max + "&leaseMs=" + lease.toMillis();
        // The timeout covers the answer's headers only: the body is the stream.
        var builder = HttpRequest.newBuilder(URI.create(url)).timeout(config.requestTimeout());
        config.headers().forEach(builder::header);
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            builder.header(config.apiKeyHeader(), config.apiKey());
        }
        var request = builder.header("Accept", "text/event-stream").header("Cache-Control", "no-cache").GET().build();
        var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response;
        try {
            response = future.get();
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        } catch (ExecutionException | CancellationException e) {
            var cause = e.getCause() == null ? e : e.getCause();
            throw new RemoteTransportException(describeIo(cause), true, null, 0, cause);
        }
        if (response.statusCode() / 100 != 2) {
            throw refused(response);
        }
        var stream = new Connection(response.body(), max);
        var thread = new Thread(stream::read, "ec-remote-sse-" + connections.incrementAndGet());
        thread.setDaemon(true);
        stream.reader = thread;
        thread.start();
        log.debug("Task stream opened at {} for up to {} task(s)", streamUrl, max);
        return stream;
    }

    private RemoteTransportException refused(HttpResponse<InputStream> response) {
        var body = "";
        try (var in = response.body()) {
            // Within the request's timeout, which itself ends with the headers; closing the stream frees the reader.
            var read = new FutureTask<>(() -> new String(in.readNBytes(4_096), StandardCharsets.UTF_8));
            var reader = new Thread(read, "ec-remote-sse-refusal");
            reader.setDaemon(true);
            reader.start();
            body = read.get(config.requestTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | ExecutionException | TimeoutException e) {
            // the status says it was refused
        }
        var status = response.statusCode();
        var retryable = status == 408 || status == 429 || status >= 500;
        var hint = status == 401 || status == 403
                ? " (check eventconductor.worker.remote.api-key, api-key-header and headers.*)"
                : status == 404 || status == 405
                ? " (an engine before 2.50, or workflow.workers.http.sse.enabled=false: use delivery=polling)" : "";
        var detail = body.isBlank() ? "" : ": " + oneLine(body);
        var retryAfter = response.headers().firstValue("Retry-After").map(value -> {
            try {
                var seconds = Long.parseLong(value.trim());
                return seconds < 0 ? null : Duration.ofSeconds(Math.min(seconds, 300));
            } catch (NumberFormatException e) {
                return null;
            }
        }).orElse(null);
        return new RemoteTransportException("the engine answered the task stream with HTTP " + status + detail + hint,
                retryable, retryAfter, status, null);
    }

    @Override
    public ReplyOutcome complete(RemoteTask task, List<Variable> variables) throws RemoteTransportException {
        return replies.complete(task, variables);
    }

    @Override
    public ReplyOutcome fail(RemoteTask task, String reason) throws RemoteTransportException {
        return replies.fail(task, reason);
    }

    @Override
    public LeaseStatus extend(RemoteTask task, Duration extension) throws RemoteTransportException {
        return replies.extend(task, extension);
    }

    // Reports during a task (TaskContext.log/resource/variables) go over HTTP like the replies.

    @Override
    public ReplyOutcome log(RemoteTask task, MessageType type, String message) throws RemoteTransportException {
        return replies.log(task, type, message);
    }

    @Override
    public ReplyOutcome resource(RemoteTask task, String name, String url) throws RemoteTransportException {
        return replies.resource(task, name, url);
    }

    @Override
    public ReplyOutcome variables(RemoteTask task, List<Variable> variables) throws RemoteTransportException {
        return replies.variables(task, variables);
    }

    @Override
    public boolean pushes() {
        return true;
    }

    @Override
    public void deactivate() throws RemoteTransportException {
        stopping = true;
        Connection stream;
        synchronized (lock) {
            stream = connection;
        }
        var deadline = System.nanoTime() + replies.stopWithin().toNanos();
        try {
            RemoteTransportException refused = null;
            try {
                replies.deactivate();
            } catch (RemoteTransportException e) {
                if (e.status() == 0) {
                    throw e; // no answer: nor to the tasks given back
                }
                refused = e;
            }
            if (stream != null) {
                stream.reader.join(LAST_EVENTS); // what was on its way arrives before the end of the stream
                stream.close();
            }
            giveBack(deadline);
            if (refused != null) {
                throw refused;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (stream != null) {
                stream.close();
            }
            var left = take(Integer.MAX_VALUE).size();
            if (left > 0) {
                log.info("{} task(s) not started before stopping are left to their leases: the engine does not answer", left);
            }
        }
    }

    /** What was pushed and nobody received, while the engine answers and until {@code deadline}, for all of it. */
    private void giveBack(long deadline) throws RemoteTransportException {
        for (var task = buffer.poll(); task != null; task = buffer.poll()) {
            var left = Duration.ofNanos(deadline - System.nanoTime());
            if (left.toMillis() <= 0) {
                buffer.add(task);
                return;
            }
            log.info("Task {} was not started before stopping; it is given back to the engine", task.describe());
            try {
                replies.release(task, left);
            } catch (RemoteTransportException e) {
                log.info("Could not give back task {} ({}); its lease will expire", task.describe(), e.getMessage());
                if (e.status() == 0) {
                    throw e; // no answer: nor to the next one
                }
            }
        }
    }

    @Override
    public void release(RemoteTask task) throws RemoteTransportException {
        replies.release(task);
    }

    @Override
    public String describe() {
        return "SSE task stream from " + streamUrl + " (replies over HTTP)";
    }

    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
            if (connection != null) {
                connection.close();
            }
        }
        if (!buffer.isEmpty()) {
            log.info("{} task(s) pushed but not started are left to their leases", buffer.size());
            buffer.clear();
        }
        replies.close();
    }

    /** Streams opened so far (for tests and diagnostics). */
    int connectionsOpened() {
        return connections.get();
    }

    /** One open event stream and the thread reading it. */
    private final class Connection {
        final InputStream in;
        final int maxTasks;
        volatile boolean ended;
        volatile boolean reported;
        volatile long endedAt;
        volatile Throwable failure;
        volatile boolean closing;
        Thread reader;
        final long openedAt = System.nanoTime();
        volatile long lastEvent = openedAt;
        volatile Duration idleTimeout = DEFAULT_IDLE;

        Connection(InputStream in, int maxTasks) {
            this.in = in;
            this.maxTasks = maxTasks;
        }

        long lifetime() {
            return endedAt - openedAt;
        }

        long idleFor() {
            return System.nanoTime() - lastEvent;
        }

        void read() {
            var parser = new SseEventParser();
            try (var reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lastEvent = System.nanoTime();
                    var event = parser.line(line);
                    if (event != null) {
                        handle(event);
                    }
                }
                log.debug("The engine ended the task stream; it is reopened on the next receive");
            } catch (IOException | RuntimeException e) {
                if (!closing) {
                    failure = e;
                }
            } finally {
                end();
            }
        }

        private void handle(SseEventParser.Event event) throws IOException {
            switch (event.name()) {
                case "task" -> buffer.add(HttpLongPollTransport.toTask(JSON.readTree(event.data())));
                case "open" -> {
                    var keepalive = JSON.readTree(event.data()).path("keepaliveMs").asLong(0);
                    if (keepalive > 0) {
                        var idle = Duration.ofMillis(keepalive).multipliedBy(3);
                        idleTimeout = idle.compareTo(MIN_IDLE) < 0 ? MIN_IDLE : idle;
                    }
                }
                default -> {
                    // ping and anything newer: the line itself was the sign of life
                }
            }
        }

        void fail(Throwable cause) {
            failure = cause;
            close();
            end();
        }

        private synchronized void end() {
            if (!ended) {
                endedAt = System.nanoTime();
                ended = true;
            }
        }

        void close() {
            closing = true;
            try {
                in.close();
            } catch (IOException | RuntimeException e) {
                log.trace("Closing the task stream failed", e);
            }
        }
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String oneLine(String text) {
        var line = text.strip().replaceAll("\\s+", " ");
        return line.length() <= 300 ? line : line.substring(0, 300) + "…";
    }

    private static String describeIo(Throwable cause) {
        var message = cause.getMessage();
        var kind = cause.getClass().getSimpleName();
        return message == null || message.isBlank() ? kind : kind + ": " + message;
    }
}
