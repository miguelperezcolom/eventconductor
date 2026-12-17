package io.mateu.workflow.worker.remote;

import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.api.TaskTracing;
import io.mateu.workflow.worker.api.TransactionAwareReplySink;
import io.mateu.workflow.worker.api.WorkerApiAutoConfiguration;
import io.mateu.workflow.worker.api.WorkerProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.util.ClassUtils;

import java.util.List;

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
 * {@link RemoteTaskTransport} bean (a custom gateway, a test double). Without Spring, {@link RemoteWorkers}
 * builds the same worker.
 */
@AutoConfiguration(after = WorkerApiAutoConfiguration.class)
@Conditional(WorkerRemoteAutoConfiguration.Configured.class)
@EnableConfigurationProperties(RemoteWorkerProperties.class)
public class WorkerRemoteAutoConfiguration {

    private static final boolean SPRING_TX = ClassUtils.isPresent(
            "org.springframework.transaction.support.TransactionSynchronizationManager",
            WorkerRemoteAutoConfiguration.class.getClassLoader());

    @Bean("eventconductorRemoteTaskTransport")
    @ConditionalOnMissingBean(RemoteTaskTransport.class)
    public RemoteTaskTransport remoteTaskTransport(RemoteWorkerProperties properties) {
        return RemoteWorkers.transport(properties);
    }

    /** {@code delivery}, normalised: polling (default), sse or grpc. */
    static String delivery(RemoteWorkerProperties properties) {
        return RemoteWorkers.delivery(properties);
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
                                              ObjectProvider<io.mateu.workflow.crypto.VariableEncryption> keys,
                                              ObjectProvider<io.mateu.workflow.worker.api.TaskTokens> tokens) {
        if (registry.isEmpty()) {
            throw new IllegalStateException("eventconductor.worker.remote is configured but the application registers "
                    + "no TaskRegistration beans: the remote worker would have nothing to serve");
        }
        // Like a Kafka worker, a remote worker receives sensitive variables sealed: with the engine's keys
        // (workflow.encryption.keys.*) it opens them for the handler and seals its answer; without, handlers
        // see the ec:enc:v1:… strings.
        var worker = RemoteWorkers.builder()
                .properties(properties)
                .registry(registry)
                .transport(transport)
                .strict(workerProperties.isStrict())
                .tracing(tracing.getIfAvailable(() -> TaskTracing.NOOP))
                .encryption(workerProperties.workerEncryption(keys.getIfAvailable()))
                .assertions(workerProperties.taskAssertionVerifier(RemoteWorkers.engineJwks(properties), null))
                .tokens(tokens.getIfAvailable(() -> workerProperties.taskTokens(properties.getUrl(), properties.getApiKey())))
                .replySink(sink -> SPRING_TX ? new TransactionAwareReplySink(sink) : sink)
                .build();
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
        return RemoteWorkers.topics(properties, registry);
    }

    /** The configured worker id, or one made up once per context (host name plus a random suffix). */
    static String workerId(RemoteWorkerProperties properties) {
        return RemoteWorkers.workerId(properties);
    }
}
