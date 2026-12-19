package io.mateu.workflow.worker.remote;

import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.api.TaskTracing;
import io.mateu.workflow.worker.api.WorkerVariableEncryption;
import io.mateu.workflow.worker.remote.http.HttpLongPollTransport;
import io.mateu.workflow.worker.remote.http.SseTaskTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.URI;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * A remote worker without Spring: what {@link WorkerRemoteAutoConfiguration} does in a Spring Boot application,
 * for a plain {@code main}, Micronaut, Quarkus or any other container.
 *
 * <pre>{@code
 * var worker = RemoteWorkers.builder()
 *         .config(Map.of("eventconductor.worker.remote.url", "https://engine.example.com",
 *                        "eventconductor.worker.remote.api-key", System.getenv("WORKER_KEY"),
 *                        "eventconductor.worker.remote.topics", "greetings"))
 *         .registrations(List.of(new TaskRegistration<>("say-hello", 1, "greetings", In.class, Out.class, handler)))
 *         .build();
 * worker.start();                                    // serves until stop()
 * Runtime.getRuntime().addShutdownHook(new Thread(worker::stop));
 * }</pre>
 *
 * <p>{@link Builder#config(Map)} takes the same keys as {@code application.properties} in Spring
 * ({@code eventconductor.worker.remote.*}, {@code eventconductor.worker.strict}), with or without the
 * {@code eventconductor.worker.remote.} prefix, in kebab, camel or environment-variable case
 * ({@code EVENTCONDUCTOR_WORKER_REMOTE_API_KEY}); durations as {@code 20s}, {@code 500ms}, {@code PT1M} or
 * milliseconds; topics as a comma-separated list or {@code topics[0]}, {@code topics[1]}…; headers as
 * {@code headers.<Header-Name>}. Nothing here loads a Spring class.
 */
public final class RemoteWorkers {

    private static final Logger log = LoggerFactory.getLogger(RemoteWorkers.class);
    static final String PREFIX = "eventconductor.worker.remote.";

    private RemoteWorkers() {
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Builds a {@link RemoteWorker}; {@link RemoteWorker#start()} it, and {@link RemoteWorker#stop()} it on shutdown. */
    public static final class Builder {

        private RemoteWorkerProperties properties = new RemoteWorkerProperties();
        private TaskRegistry registry;
        private RemoteTaskTransport transport;
        private boolean strict;
        private TaskTracing tracing = TaskTracing.NOOP;
        private WorkerVariableEncryption encryption = WorkerVariableEncryption.NONE;
        private UnaryOperator<TaskReplySink> replySink = UnaryOperator.identity();
        private io.mateu.workflow.security.signing.TaskAssertionVerifier assertions;
        private io.mateu.workflow.worker.api.TaskTokens tokens;

        /** Where TaskContext.tokenFor gets tokens (null: none). */
        public Builder tokens(io.mateu.workflow.worker.api.TaskTokens tokens) {
            this.tokens = tokens;
            return this;
        }

        private Builder() {
        }

        /** The settings, already bound (Spring binds them from {@code eventconductor.worker.remote.*}). */
        public Builder properties(RemoteWorkerProperties properties) {
            this.properties = Objects.requireNonNull(properties, "properties");
            return this;
        }

        /**
         * The settings, from configuration keys (see the class comment); applied over the current ones, so it
         * may be called more than once — a file first, then the environment. {@code eventconductor.worker.strict}
         * is read too. Unknown keys are ignored.
         */
        public Builder config(Map<String, ?> config) {
            strict = bind(config, properties, strict);
            return this;
        }

        /** The tasks this worker serves. */
        public Builder registrations(Collection<? extends TaskRegistration<?, ?>> registrations) {
            this.registry = new TaskRegistry(List.copyOf(registrations));
            return this;
        }

        public Builder registry(TaskRegistry registry) {
            this.registry = Objects.requireNonNull(registry, "registry");
            return this;
        }

        /** A transport of your own (a custom gateway, a test double); by default the one the settings describe. */
        public Builder transport(RemoteTaskTransport transport) {
            this.transport = transport;
            return this;
        }

        /** A task no handler serves: {@code false} (default) logs it and leaves it; {@code true} fails it. */
        public Builder strict(boolean strict) {
            this.strict = strict;
            return this;
        }

        public Builder tracing(TaskTracing tracing) {
            this.tracing = tracing == null ? TaskTracing.NOOP : tracing;
            return this;
        }

        /** How sealed (sensitive) variables are opened for handlers and their answers sealed; none by default. */
        /** Checks every task's engine assertion before it runs (null: none). */
        public Builder assertions(io.mateu.workflow.security.signing.TaskAssertionVerifier assertions) {
            this.assertions = assertions;
            return this;
        }

        public Builder encryption(WorkerVariableEncryption encryption) {
            this.encryption = encryption == null ? WorkerVariableEncryption.NONE : encryption;
            return this;
        }

        /** Wraps the sink replies go through (Spring wraps it so a reply waits for the handler's transaction). */
        public Builder replySink(UnaryOperator<TaskReplySink> replySink) {
            this.replySink = replySink == null ? UnaryOperator.identity() : replySink;
            return this;
        }

        public RemoteWorker build() {
            if (registry == null || registry.isEmpty()) {
                throw new IllegalStateException("The remote worker has no TaskRegistration to serve: register at "
                        + "least one (registrations(...))");
            }
            var transport = this.transport != null ? this.transport : RemoteWorkers.transport(properties);
            var topics = topics(properties, registry);
            var settings = new RemoteWorker.Settings(workerId(properties), topics, properties.getConcurrency(),
                    properties.getWait(), properties.getLease(), properties.getHeartbeatInterval(),
                    properties.getBackoffInitial(), properties.getBackoffMax(), properties.getReplyAttempts(),
                    properties.getShutdownGrace());
            var registry = this.registry;
            var strict = this.strict;
            var tracing = this.tracing;
            var encryption = this.encryption;
            var replySink = this.replySink;
            var assertions = this.assertions;
            var tokens = this.tokens;
            var worker = new RemoteWorker(transport, settings, (sink, cancellations) -> new TaskDispatcher(registry,
                    replySink.apply(sink), cancellations, strict, tracing, encryption).verifyingAssertions(assertions)
                    .withTokens(tokens));
            log.info("EventConductor remote worker serves {} on topics {} via {}", registry.refs(), topics,
                    transport.describe());
            return worker;
        }
    }

    // -- what the settings mean ----------------------------------------------------------------------------

    /** The engine's JWKS, from the url the worker polls; null for a gRPC-only worker (set task-assertions.jwks-uri). */
    public static String engineJwks(RemoteWorkerProperties properties) {
        var url = properties.getUrl();
        if (url == null || url.isBlank()) return null;
        var base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        return base + "/workflow/.well-known/jwks.json";
    }

    /** The transport the settings describe: HTTP long-polling (default), SSE or gRPC. */
    public static RemoteTaskTransport transport(RemoteWorkerProperties properties) {
        var transport = properties.getTransport() == null ? "http"
                : properties.getTransport().trim().toLowerCase(Locale.ROOT);
        // transport=sse / transport=grpc are short for http + delivery=sse / delivery=grpc
        if (transport.equals("sse") || transport.equals("grpc")) {
            properties.setDelivery(transport);
            transport = "http";
        }
        var delivery = delivery(properties);
        if (delivery.equals(RemoteWorkerProperties.DELIVERY_GRPC)) {
            return GrpcDelivery.transport(properties, workerId(properties));
        }
        if (properties.getUrl() == null || properties.getUrl().isBlank()) {
            throw new IllegalStateException("eventconductor.worker.remote.url is required with delivery=" + delivery);
        }
        return switch (transport) {
            case "http", "http-long-poll", "long-poll" -> {
                var config = new HttpLongPollTransport.Config(
                        URI.create(properties.getUrl().trim()), properties.getApiPath(), properties.getApiKey(),
                        properties.getApiKeyHeader(), properties.getHeaders(), workerId(properties),
                        properties.getConnectTimeout(), properties.getRequestTimeout());
                yield delivery.equals("sse") ? new SseTaskTransport(config) : new HttpLongPollTransport(config);
            }
            case "websocket" -> throw new IllegalStateException(
                    "eventconductor.worker.remote.transport=websocket is planned but not available in this "
                            + "version (see WORKER-TRANSPORTS-PLAN.md); use transport=http");
            default -> throw new IllegalStateException("Unknown eventconductor.worker.remote.transport '"
                    + properties.getTransport() + "': use http");
        };
    }

    /** {@code delivery}, normalised: polling (default), sse or grpc. */
    static String delivery(RemoteWorkerProperties properties) {
        var delivery = properties.getDelivery() == null ? "" : properties.getDelivery().trim().toLowerCase(Locale.ROOT);
        return switch (delivery) {
            case "", "polling", "poll", "long-poll", "long-polling" -> RemoteWorkerProperties.DELIVERY_POLLING;
            case "sse", "stream", "server-sent-events" -> "sse";
            case "grpc" -> RemoteWorkerProperties.DELIVERY_GRPC;
            default -> throw new IllegalStateException("Unknown eventconductor.worker.remote.delivery '"
                    + properties.getDelivery() + "': use polling, sse or grpc");
        };
    }

    /** The topics to serve: the configured ones, else those the registrations declare. */
    static List<String> topics(RemoteWorkerProperties properties, TaskRegistry registry) {
        var topics = new LinkedHashSet<String>();
        properties.getTopics().stream().filter(t -> t != null && !t.isBlank()).map(String::trim).forEach(topics::add);
        if (topics.isEmpty()) {
            for (var ref : registry.refs()) {
                var registration = registry.lookup(ref);
                if (registration != null && registration.topic() != null && !registration.topic().isBlank()) {
                    topics.add(registration.topic().trim());
                }
            }
        }
        if (topics.isEmpty()) {
            throw new IllegalStateException("The remote worker does not know which topics to serve: none of its "
                    + "TaskRegistrations " + registry.refs() + " declares a topic. Set eventconductor.worker.remote.topics.");
        }
        return List.copyOf(topics);
    }

    /** The configured worker id, or one made up once (host name plus a random suffix). */
    static String workerId(RemoteWorkerProperties properties) {
        synchronized (properties) {
            if (properties.getWorkerId() == null || properties.getWorkerId().isBlank()) {
                String host;
                try {
                    host = InetAddress.getLocalHost().getHostName();
                } catch (Exception e) {
                    host = "worker";
                }
                properties.setWorkerId(host + "-" + UUID.randomUUID().toString().substring(0, 8));
            }
            return properties.getWorkerId().trim();
        }
    }

    // -- binding configuration keys --------------------------------------------------------------------------

    private static final Pattern INDEXED = Pattern.compile("(.*?)[\\[_](\\d+)\\]?_?$");

    /** The setters, by the property's name with the separators and case taken out ("apikeyheader"). */
    private static final Map<String, BiConsumer<RemoteWorkerProperties, String>> SETTERS = Map.ofEntries(
            Map.entry("enabled", (p, v) -> p.setEnabled(bool(v))),
            Map.entry("transport", RemoteWorkerProperties::setTransport),
            Map.entry("delivery", RemoteWorkerProperties::setDelivery),
            Map.entry("url", RemoteWorkerProperties::setUrl),
            Map.entry("apipath", RemoteWorkerProperties::setApiPath),
            Map.entry("apikey", RemoteWorkerProperties::setApiKey),
            Map.entry("apikeyheader", RemoteWorkerProperties::setApiKeyHeader),
            Map.entry("workerid", RemoteWorkerProperties::setWorkerId),
            Map.entry("concurrency", (p, v) -> p.setConcurrency(Integer.parseInt(v.trim()))),
            Map.entry("wait", (p, v) -> p.setWait(duration(v))),
            Map.entry("lease", (p, v) -> p.setLease(duration(v))),
            Map.entry("heartbeatinterval", (p, v) -> p.setHeartbeatInterval(duration(v))),
            Map.entry("backoffinitial", (p, v) -> p.setBackoffInitial(duration(v))),
            Map.entry("backoffmax", (p, v) -> p.setBackoffMax(duration(v))),
            Map.entry("replyattempts", (p, v) -> p.setReplyAttempts(Integer.parseInt(v.trim()))),
            Map.entry("shutdowngrace", (p, v) -> p.setShutdownGrace(duration(v))),
            Map.entry("connecttimeout", (p, v) -> p.setConnectTimeout(duration(v))),
            Map.entry("requesttimeout", (p, v) -> p.setRequestTimeout(duration(v))),
            Map.entry("grpctarget", (p, v) -> p.getGrpc().setTarget(v)),
            Map.entry("grpctls", (p, v) -> p.getGrpc().setTls(bool(v))),
            Map.entry("grpcmaxmessagesize", (p, v) -> p.getGrpc().setMaxMessageSize(v)));

    /**
     * Binds {@code config} onto {@code properties}; answers {@code eventconductor.worker.strict} (or
     * {@code strict} when absent).
     */
    static boolean bind(Map<String, ?> config, RemoteWorkerProperties properties, boolean strict) {
        var indexedTopics = new TreeMap<Integer, String>();
        for (var entry : config.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            var key = entry.getKey().trim();
            var value = String.valueOf(entry.getValue());
            if (normal(key).equals("eventconductorworkerstrict")) {
                strict = bool(value);
                continue;
            }
            var local = local(key);
            if (local == null) {
                continue;
            }
            if (local.regionMatches(true, 0, "headers.", 0, "headers.".length())) {
                // the header's own name keeps its case: headers.X-Api-Tenant
                properties.getHeaders().put(local.substring("headers.".length()), value);
                continue;
            }
            var name = normal(local);
            if (name.equals("topics")) {
                properties.setTopics(split(value));
                continue;
            }
            var indexed = INDEXED.matcher(local);
            if (indexed.matches() && normal(indexed.group(1)).equals("topics")) {
                indexedTopics.put(Integer.parseInt(indexed.group(2)), value.trim());
                continue;
            }
            var setter = SETTERS.get(name);
            if (setter != null && !value.isBlank()) {
                try {
                    setter.accept(properties, value.trim());
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("Invalid value for " + key + ": '" + value + "'", e);
                }
            } else if (setter != null && (name.equals("apikey") || name.equals("url") || name.equals("workerid"))) {
                setter.accept(properties, null);   // an empty ${VAR:} clears it
            }
        }
        if (!indexedTopics.isEmpty()) {
            properties.setTopics(new ArrayList<>(indexedTopics.values()));
        }
        return strict;
    }

    /** The key without the {@code eventconductor.worker.remote} prefix, in whatever case; null if it has another prefix. */
    private static String local(String key) {
        if (key.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            return key.substring(PREFIX.length());
        }
        var envPrefix = "EVENTCONDUCTOR_WORKER_REMOTE_";
        if (key.regionMatches(true, 0, envPrefix, 0, envPrefix.length())) {
            return key.substring(envPrefix.length());
        }
        if (normal(key).startsWith("eventconductor")) {
            return null;   // eventconductor.worker.strict, eventconductor.worker.kafka.…: not ours
        }
        if (key.equals(key.toUpperCase(Locale.ROOT))) {
            return null;   // an environment variable without the prefix (URL, WAIT…) is someone else's
        }
        return key.contains(".") && !key.regionMatches(true, 0, "headers.", 0, 8)
                && !key.regionMatches(true, 0, "grpc.", 0, 5) ? null : key;
    }

    private static String normal(String key) {
        return key.replaceAll("[-_.\\s]", "").toLowerCase(Locale.ROOT);
    }

    private static List<String> split(String value) {
        var topics = new ArrayList<String>();
        for (var topic : value.split(",")) {
            if (!topic.isBlank()) {
                topics.add(topic.trim());
            }
        }
        return topics;
    }

    private static boolean bool(String value) {
        return Boolean.parseBoolean(value.trim());
    }

    /** {@code PT20S}, {@code 20s}, {@code 500ms}, {@code 2m}, {@code 1h}, {@code 1d}, or milliseconds. */
    static Duration duration(String value) {
        var v = value.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("pt") || v.startsWith("p")) {
            try {
                return Duration.parse(v.toUpperCase(Locale.ROOT));
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("not a duration: " + value, e);
            }
        }
        var m = Pattern.compile("(\\d+)\\s*(ns|us|ms|s|m|h|d)?").matcher(v);
        if (!m.matches()) {
            throw new IllegalArgumentException("not a duration: " + value);
        }
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2) == null ? "ms" : m.group(2)) {
            case "ns" -> Duration.ofNanos(n);
            case "us" -> Duration.ofNanos(n * 1000);
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            case "h" -> Duration.ofHours(n);
            case "d" -> Duration.ofDays(n);
            default -> Duration.ofMillis(n);
        };
    }
}
