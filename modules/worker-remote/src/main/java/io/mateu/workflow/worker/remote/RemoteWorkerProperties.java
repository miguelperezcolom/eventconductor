package io.mateu.workflow.worker.remote;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The remote worker: the application's {@code TaskRegistration}s served from this process, over the network,
 * to an engine elsewhere. Active when {@code eventconductor.worker.remote.url} is set.
 *
 * <pre>
 *   eventconductor:
 *     worker:
 *       remote:
 *         transport: http                 # http today; websocket, grpc planned
 *         delivery: polling               # or sse (2.50): tasks pushed on a Server-Sent Events stream
 *         url: https://engine.example.com # the engine's root URL
 *         api-key: ${WORKER_KEY}          # one of the engine's workflow.workers.http.api-keys
 *         api-key-header: X-Api-Key       # the header it travels in
 *         headers:                        # extra headers on every request (a gateway's own credential, ...)
 *           X-Gateway-Key: ${GATEWAY_KEY}
 *         topics: [payments]              # default: the topics of the TaskRegistrations
 *         concurrency: 4
 *         wait: 20s                       # how long one long-poll waits for tasks
 *         lease: 60s                      # how long a task is ours without a heartbeat
 *         heartbeat-interval: 20s         # default: a third of the lease
 * </pre>
 *
 * <p>Over gRPC instead of long-polling (2.50; add {@code io.mateu.workflow:worker-grpc-api}):
 * <pre>
 *   eventconductor:
 *     worker:
 *       remote:
 *         delivery: grpc
 *         api-key: ${WORKER_KEY}          # sent as x-api-key metadata
 *         grpc:
 *           target: engine.example.com:9095
 *           tls: true
 * </pre>
 */
@ConfigurationProperties(prefix = "eventconductor.worker.remote")
public class RemoteWorkerProperties {

    /** {@link #delivery}: HTTP long-polling. */
    public static final String DELIVERY_POLLING = "polling";
    /** {@link #delivery}: one bidirectional gRPC stream. */
    public static final String DELIVERY_GRPC = "grpc";

    /** Turns the remote worker off without removing its url (a profile, a test). */
    private boolean enabled = true;

    /**
     * How to reach the engine: {@code http}. {@code sse} is short for {@code http} with {@code delivery=sse};
     * {@code grpc} for {@link #delivery} {@code grpc}; {@code websocket}: planned.
     */
    private String transport = "http";

    /**
     * How tasks reach the worker (2.50): {@code polling} (default) long-polls {@code /activate};
     * {@code sse} holds a Server-Sent Events stream ({@code /stream}) the engine pushes tasks on, with replies,
     * heartbeats and failures over the same HTTP endpoints; {@code grpc} uses one bidirectional gRPC stream to
     * {@link Grpc#getTarget() grpc.target} for everything (needs worker-grpc-api on the classpath). {@code sse}
     * and {@code grpc} need an engine 2.50+.
     */
    private String delivery = DELIVERY_POLLING;

    /** The engine's root URL, e.g. {@code http://localhost:8080}; the worker API is under {@link #apiPath}. */
    private String url;

    /** Where the engine serves the worker API, relative to {@link #url}. */
    private String apiPath = "/workflow/api/workers";

    /** The worker credential: one of the engine's {@code workflow.workers.http.api-keys} (or its api key). */
    private String apiKey;

    /** The header the {@link #apiKey} travels in. */
    private String apiKeyHeader = "X-Api-Key";

    /** Extra headers sent on every request — e.g. the key of a gateway or proxy in front of the engine. */
    private Map<String, String> headers = new LinkedHashMap<>();

    /** The step topics to serve. Empty: the topics declared by the application's TaskRegistrations. */
    private List<String> topics = new ArrayList<>();

    /** How the engine names this worker (on leases and in logs). Default: host name plus a random suffix. */
    private String workerId;

    /** How many tasks run at once; the worker only asks for as many as it has free. */
    private int concurrency = 4;

    /** How long one long-poll waits for tasks (the engine caps it with its {@code max-wait}). */
    private Duration wait = Duration.ofSeconds(20);

    /** How long a task stays this worker's without a heartbeat (the engine caps it with its {@code max-lease}). */
    private Duration lease = Duration.ofSeconds(60);

    /** How often a running task's lease is extended. Default: a third of {@link #lease}. */
    private Duration heartbeatInterval;

    /** First pause after the engine could not be reached; doubles (with jitter) up to {@link #backoffMax}. */
    private Duration backoffInitial = Duration.ofMillis(500);

    /** The longest pause between attempts to reach the engine. */
    private Duration backoffMax = Duration.ofSeconds(30);

    /** How many times a reply is sent while the engine is unavailable before the task is left to its lease. */
    private int replyAttempts = 10;

    /** How long stopping waits for running tasks before leaving them to their leases. */
    private Duration shutdownGrace = Duration.ofSeconds(30);

    /** TCP connect timeout. */
    private Duration connectTimeout = Duration.ofSeconds(10);

    /** Timeout of every call but the long-poll, and the margin added to the long-poll's wait. */
    private Duration requestTimeout = Duration.ofSeconds(30);

    private final Grpc grpc = new Grpc();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getTransport() {
        return transport;
    }

    public void setTransport(String transport) {
        this.transport = transport;
    }

    public String getDelivery() {
        return delivery;
    }

    public void setDelivery(String delivery) {
        this.delivery = delivery;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getApiPath() {
        return apiPath;
    }

    public void setApiPath(String apiPath) {
        this.apiPath = apiPath;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getApiKeyHeader() {
        return apiKeyHeader;
    }

    public void setApiKeyHeader(String apiKeyHeader) {
        this.apiKeyHeader = apiKeyHeader;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }

    public void setHeaders(Map<String, String> headers) {
        this.headers = headers == null ? new LinkedHashMap<>() : headers;
    }

    public List<String> getTopics() {
        return topics;
    }

    public void setTopics(List<String> topics) {
        this.topics = topics == null ? new ArrayList<>() : topics;
    }

    public String getWorkerId() {
        return workerId;
    }

    public void setWorkerId(String workerId) {
        this.workerId = workerId;
    }

    public int getConcurrency() {
        return concurrency;
    }

    public void setConcurrency(int concurrency) {
        this.concurrency = concurrency;
    }

    public Duration getWait() {
        return wait;
    }

    public void setWait(Duration wait) {
        this.wait = wait;
    }

    public Duration getLease() {
        return lease;
    }

    public void setLease(Duration lease) {
        this.lease = lease;
    }

    public Duration getHeartbeatInterval() {
        return heartbeatInterval;
    }

    public void setHeartbeatInterval(Duration heartbeatInterval) {
        this.heartbeatInterval = heartbeatInterval;
    }

    public Duration getBackoffInitial() {
        return backoffInitial;
    }

    public void setBackoffInitial(Duration backoffInitial) {
        this.backoffInitial = backoffInitial;
    }

    public Duration getBackoffMax() {
        return backoffMax;
    }

    public void setBackoffMax(Duration backoffMax) {
        this.backoffMax = backoffMax;
    }

    public int getReplyAttempts() {
        return replyAttempts;
    }

    public void setReplyAttempts(int replyAttempts) {
        this.replyAttempts = replyAttempts;
    }

    public Duration getShutdownGrace() {
        return shutdownGrace;
    }

    public void setShutdownGrace(Duration shutdownGrace) {
        this.shutdownGrace = shutdownGrace;
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public void setRequestTimeout(Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
    }

    public Grpc getGrpc() {
        return grpc;
    }

    /** gRPC delivery ({@code delivery=grpc}). */
    public static class Grpc {

        /** The engine's gRPC worker port, {@code host:port} (or any gRPC target, e.g. {@code dns:///engine:9095}). */
        private String target;

        /** Whether the channel uses TLS (the JVM's trust store). Off by default, like the engine's gRPC server. */
        private boolean tls;

        /**
         * The largest gRPC message this worker takes from the engine, and sends: a number of bytes, or one
         * with a unit ({@code 16MB}, {@code 512KB}; binary multiples, as the engine's
         * {@code workflow.workers.grpc.max-inbound-message-size}, which it should match). gRPC's own default
         * (4 MiB) is under what one task may carry (8 MiB of variables). A completion over it is not sent:
         * the task is reported failed instead.
         */
        private String maxMessageSize = "16MB";

        public String getMaxMessageSize() {
            return maxMessageSize;
        }

        public void setMaxMessageSize(String maxMessageSize) {
            bytes(maxMessageSize); // refuse a value that does not parse where it is set
            this.maxMessageSize = maxMessageSize;
        }

        /** {@link #getMaxMessageSize()} in bytes. */
        public int maxMessageBytes() {
            return bytes(maxMessageSize);
        }

        static int bytes(String size) {
            var text = size == null ? "" : size.trim().toUpperCase(java.util.Locale.ROOT);
            var matcher = java.util.regex.Pattern.compile("(\\d+)\\s*(B|KB|MB|GB)?").matcher(text);
            if (!matcher.matches()) {
                throw new IllegalArgumentException("grpc.max-message-size must be a number of bytes, or one with "
                        + "a unit (KB, MB, GB), not '" + size + "'");
            }
            var unit = matcher.group(2) == null ? "B" : matcher.group(2);
            var bytes = Long.parseLong(matcher.group(1)) * switch (unit) {
                case "KB" -> 1024L;
                case "MB" -> 1024L * 1024;
                case "GB" -> 1024L * 1024 * 1024;
                default -> 1L;
            };
            if (bytes <= 0 || bytes > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("grpc.max-message-size must be between 1 byte and 2GB, not '"
                        + size + "'");
            }
            return (int) bytes;
        }

        public String getTarget() {
            return target;
        }

        public void setTarget(String target) {
            this.target = target;
        }

        public boolean isTls() {
            return tls;
        }

        public void setTls(boolean tls) {
            this.tls = tls;
        }
    }
}
