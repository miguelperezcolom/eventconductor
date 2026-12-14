package io.mateu.workflow.worker.remote;

import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.api.TaskTracing;
import io.mateu.workflow.worker.api.TransactionAwareReplySink;
import io.mateu.workflow.worker.api.WorkerApiAutoConfiguration;
import io.mateu.workflow.worker.api.WorkerProperties;
import io.mateu.workflow.worker.remote.http.HttpLongPollTransport;
import io.mateu.workflow.worker.remote.http.SseTaskTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.util.ClassUtils;

import java.net.InetAddress;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The remote worker: the application's {@code TaskRegistration}s — the same ones worker-embedded runs in the
 * engine's JVM and worker-kafka serves over Kafka — served from this process to an engine elsewhere, over the
 * transport {@code eventconductor.worker.remote.transport} names (HTTP), receiving tasks as
 * {@code eventconductor.worker.remote.delivery} says: long-polling (default), an SSE stream or a gRPC stream (2.50).
 *
 * <p>Active when {@code eventconductor.worker.remote.url} (or, for {@code delivery=grpc},
 * {@code eventconductor.worker.remote.grpc.target}) is set, so having the module on the classpath of an
 * application that does not configure it (an engine's own tests, say) changes nothing. Its dispatcher is its
 * own, built over the worker's lease-aware reply sink, and is not exposed as a {@link TaskDispatcher} bean: it
 * cannot clash with an embedded or Kafka worker's, and it ignores any {@link TaskReplySink} bean — a remote task
 * can only be answered over the transport it came from. An application may supply its own
 * {@link RemoteTaskTransport} bean (a custom gateway, a test double).
 */
@AutoConfiguration(after = WorkerApiAutoConfiguration.class)
@Conditional(WorkerRemoteAutoConfiguration.Configured.class)
@EnableConfigurationProperties(RemoteWorkerProperties.class)
public class WorkerRemoteAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(WorkerRemoteAutoConfiguration.class);
    private static final boolean SPRING_TX = ClassUtils.isPresent(
            "org.springframework.transaction.support.TransactionSynchronizationManager",
            WorkerRemoteAutoConfiguration.class.getClassLoader());

    @Bean("eventconductorRemoteTaskTransport")
    @ConditionalOnMissingBean(RemoteTaskTransport.class)
    public RemoteTaskTransport remoteTaskTransport(RemoteWorkerProperties properties) {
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

    /** {@code delivery}: whether tasks arrive over an SSE stream. */
    static boolean sse(RemoteWorkerProperties properties) {
        return delivery(properties).equals("sse");
    }

    @Bean("eventconductorRemoteWorker")
    @ConditionalOnMissingBean(RemoteWorkerLifecycle.class)
    public RemoteWorkerLifecycle remoteWorker(RemoteWorkerProperties properties, RemoteTaskTransport transport,
                                              TaskRegistry registry, WorkerProperties workerProperties,
                                              ObjectProvider<TaskTracing> tracing,
                                              ObjectProvider<io.mateu.workflow.crypto.VariableEncryption> keys) {
        if (registry.isEmpty()) {
            throw new IllegalStateException("eventconductor.worker.remote is configured but the application registers "
                    + "no TaskRegistration beans: the remote worker would have nothing to serve");
        }
        var topics = topics(properties, registry);
        var settings = new RemoteWorker.Settings(workerId(properties), topics, properties.getConcurrency(),
                properties.getWait(), properties.getLease(), properties.getHeartbeatInterval(),
                properties.getBackoffInitial(), properties.getBackoffMax(), properties.getReplyAttempts(),
                properties.getShutdownGrace());
        var taskTracing = tracing.getIfAvailable(() -> TaskTracing.NOOP);
        // Like a Kafka worker, a remote worker receives sensitive variables sealed: with the engine's keys
        // (workflow.encryption.keys.*) it opens them for the handler and seals its answer; without, handlers
        // see the ec:enc:v1:… strings.
        var encryption = workerProperties.workerEncryption(keys.getIfAvailable());
        var worker = new RemoteWorker(transport, settings, (sink, cancellations) -> new TaskDispatcher(registry,
                SPRING_TX ? new TransactionAwareReplySink(sink) : sink, cancellations, workerProperties.isStrict(),
                taskTracing, encryption));
        log.info("EventConductor remote worker serves {} on topics {} via {}", registry.refs(), topics,
                transport.describe());
        return new RemoteWorkerLifecycle(worker, properties.isEnabled());
    }

    /** Configured: a url (polling) or a gRPC target. */
    static class Configured extends AnyNestedCondition {

        Configured() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "eventconductor.worker.remote", name = "url")
        static class Url {
        }

        @ConditionalOnProperty(prefix = "eventconductor.worker.remote.grpc", name = "target")
        static class GrpcTarget {
        }
    }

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

    /** The configured worker id, or one made up once per context (host name plus a random suffix). */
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
}
