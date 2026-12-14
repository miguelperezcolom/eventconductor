package io.mateu.workflow.worker.remote;

import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.WorkerApiAutoConfiguration;
import io.mateu.workflow.worker.remote.http.HttpLongPollTransport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class WorkerRemoteAutoConfigurationTest {

    public record In(String name) {
    }

    public record Out(String greeting) {
    }

    @Configuration(proxyBeanMethods = false)
    static class Tasks {
        @Bean
        TaskRegistration<In, Out> greet() {
            return new TaskRegistration<>("greet", 1, "greetings", In.class, Out.class,
                    (TaskHandler<In, Out>) (input, context) -> new Out("Hello"));
        }

        @Bean
        TaskRegistration<In, Out> farewell() {
            return new TaskRegistration<>("farewell", 1, "greetings", In.class, Out.class,
                    (TaskHandler<In, Out>) (input, context) -> new Out("Bye"));
        }

        @Bean
        TaskRegistration<In, Out> audit() {
            return new TaskRegistration<>("audit", 1, "audit", In.class, Out.class,
                    (TaskHandler<In, Out>) (input, context) -> new Out("ok"));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Untopical {
        @Bean
        TaskRegistration<In, Out> greet() {
            return new TaskRegistration<>("greet", 1, " ", In.class, Out.class,
                    (TaskHandler<In, Out>) (input, context) -> new Out("Hello"));
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class OwnTransport {
        static final RemoteTaskTransport TRANSPORT = mock(RemoteTaskTransport.class);

        @Bean
        RemoteTaskTransport myTransport() {
            return TRANSPORT;
        }
    }

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(WorkerApiAutoConfiguration.class,
                    WorkerRemoteAutoConfiguration.class))
            .withPropertyValues("eventconductor.worker.remote.enabled=false");

    @Test
    void withoutAUrlNothingIsWired() {
        runner.withUserConfiguration(Tasks.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(RemoteWorkerLifecycle.class);
            assertThat(context).doesNotHaveBean(RemoteTaskTransport.class);
        });
    }

    @Test
    void withAUrlTheHttpTransportServesTheTopicsOfTheRegistrations() {
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine:8080",
                        "eventconductor.worker.remote.api-key=k",
                        "eventconductor.worker.remote.headers.X-Gateway-Key=g",
                        "eventconductor.worker.remote.concurrency=3",
                        "eventconductor.worker.remote.wait=5s",
                        "eventconductor.worker.remote.lease=30s")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(RemoteTaskTransport.class)).isInstanceOf(HttpLongPollTransport.class);
                    assertThat(context.getBean(RemoteTaskTransport.class).describe())
                            .isEqualTo("HTTP long-polling to http://engine:8080/workflow/api/workers");
                    var lifecycle = context.getBean(RemoteWorkerLifecycle.class);
                    var settings = lifecycle.worker().settings();
                    assertThat(settings.topics()).containsExactly("greetings", "audit");
                    assertThat(settings.concurrency()).isEqualTo(3);
                    assertThat(settings.pollWait()).isEqualTo(Duration.ofSeconds(5));
                    assertThat(settings.heartbeatInterval()).isEqualTo(Duration.ofSeconds(10));
                    assertThat(settings.workerId()).isNotBlank();
                    assertThat(lifecycle.isAutoStartup()).isFalse();
                    assertThat(lifecycle.isRunning()).isFalse();
                    assertThat(context).as("its dispatcher is private: no clash with another transport's")
                            .doesNotHaveBean(TaskDispatcher.class);
                });
    }

    @Test
    void configuredTopicsAndWorkerIdWin() {
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=https://engine",
                        "eventconductor.worker.remote.topics=reservas-ana, ,audit",
                        "eventconductor.worker.remote.worker-id=ana-laptop",
                        "eventconductor.worker.remote.heartbeat-interval=7s")
                .run(context -> {
                    var settings = context.getBean(RemoteWorkerLifecycle.class).worker().settings();
                    assertThat(settings.topics()).containsExactly("reservas-ana", "audit");
                    assertThat(settings.workerId()).isEqualTo("ana-laptop");
                    assertThat(settings.heartbeatInterval()).isEqualTo(Duration.ofSeconds(7));
                });
    }

    @Test
    void anApplicationsOwnTransportIsUsed() {
        runner.withUserConfiguration(Tasks.class, OwnTransport.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine")
                .run(context -> assertThat(context.getBean(RemoteTaskTransport.class)).isSameAs(OwnTransport.TRANSPORT));
    }

    @Test
    void thePlannedTransportsFailFastWithAPointerToThePlan() {
        for (var planned : List.of("websocket")) {
            runner.withUserConfiguration(Tasks.class)
                    .withPropertyValues("eventconductor.worker.remote.url=http://engine",
                            "eventconductor.worker.remote.transport=" + planned)
                    .run(context -> assertThat(context).getFailure().rootCause()
                            .hasMessageContaining("planned but not available").hasMessageContaining("WORKER-TRANSPORTS-PLAN"));
        }
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine",
                        "eventconductor.worker.remote.transport=carrier-pigeon")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("Unknown eventconductor.worker.remote.transport 'carrier-pigeon'"));
    }

    @Test
    void deliverySseReceivesOverTheTaskStreamAndTransportSseIsShortForIt() {
        for (var setting : List.of("eventconductor.worker.remote.delivery=SSE",
                "eventconductor.worker.remote.transport=sse")) {
            runner.withUserConfiguration(Tasks.class)
                    .withPropertyValues("eventconductor.worker.remote.url=http://engine:8080", setting)
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context.getBean(RemoteTaskTransport.class))
                                .isInstanceOf(io.mateu.workflow.worker.remote.http.SseTaskTransport.class);
                        assertThat(context.getBean(RemoteTaskTransport.class).describe()).isEqualTo(
                                "SSE task stream from http://engine:8080/workflow/api/workers/stream (replies over HTTP)");
                    });
        }
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine:8080",
                        "eventconductor.worker.remote.delivery=polling")
                .run(context -> assertThat(context.getBean(RemoteTaskTransport.class))
                        .isInstanceOf(HttpLongPollTransport.class));
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine:8080",
                        "eventconductor.worker.remote.delivery=telepathy")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("Unknown eventconductor.worker.remote.delivery 'telepathy'"));
    }

    @Test
    void grpcDeliveryStreamsToTheTargetWithoutAUrl() {
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.delivery=GRPC",
                        "eventconductor.worker.remote.grpc.target=engine:9095",
                        "eventconductor.worker.remote.grpc.tls=true",
                        "eventconductor.worker.remote.api-key=k")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var transport = context.getBean(RemoteTaskTransport.class);
                    assertThat(transport).isInstanceOf(io.mateu.workflow.worker.remote.grpc.GrpcStreamTransport.class);
                    assertThat(transport.describe()).isEqualTo("gRPC stream to engine:9095 (TLS)");
                    assertThat(context.getBean(RemoteWorkerProperties.class).getGrpc().isTls()).isTrue();
                    assertThat(context.getBean(RemoteWorkerLifecycle.class).worker().settings().topics())
                            .containsExactly("greetings", "audit");
                });
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine",
                        "eventconductor.worker.remote.transport=grpc",
                        "eventconductor.worker.remote.grpc.target=engine:9095")
                .run(context -> assertThat(context.getBean(RemoteTaskTransport.class).describe())
                        .isEqualTo("gRPC stream to engine:9095 (plaintext)"));
    }

    @Test
    void aMisconfiguredDeliveryIsAStartupError() {
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine",
                        "eventconductor.worker.remote.delivery=grpc")
                .run(context -> assertThat(context).getFailure().rootCause().hasMessageContaining("grpc.target"));
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine",
                        "eventconductor.worker.remote.delivery=carrier-pigeon")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("Unknown eventconductor.worker.remote.delivery 'carrier-pigeon'"));
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.grpc.target=engine:9095")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("url is required with delivery=polling"));
    }

    @Test
    void nothingToServeIsAStartupError() {
        runner.withPropertyValues("eventconductor.worker.remote.url=http://engine")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("no TaskRegistration beans"));
        runner.withUserConfiguration(Untopical.class)
                .withPropertyValues("eventconductor.worker.remote.url=http://engine")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("Set eventconductor.worker.remote.topics"));
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=engine:8080")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("absolute http(s) URL"));
    }

    @Test
    void enabledByDefaultItStartsAndStopsWithTheContext() {
        try (var engine = new FakeEngine().start()) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(WorkerApiAutoConfiguration.class,
                            WorkerRemoteAutoConfiguration.class))
                    .withUserConfiguration(Tasks.class)
                    .withPropertyValues("eventconductor.worker.remote.url=" + engine.url(),
                            "eventconductor.worker.remote.wait=100ms")
                    .run(context -> {
                        var lifecycle = context.getBean(RemoteWorkerLifecycle.class);
                        assertThat(lifecycle.isAutoStartup()).isTrue();
                        assertThat(lifecycle.isRunning()).isTrue();
                        lifecycle.stop();
                        assertThat(lifecycle.isRunning()).isFalse();
                        lifecycle.start();
                        assertThat(lifecycle.isRunning()).isTrue();
                    });
        }
    }

    @Test
    void everyPropertyBinds() {
        runner.withUserConfiguration(Tasks.class)
                .withPropertyValues("eventconductor.worker.remote.url=https://engine",
                        "eventconductor.worker.remote.transport=http",
                        "eventconductor.worker.remote.api-path=/gw/workers",
                        "eventconductor.worker.remote.api-key=k",
                        "eventconductor.worker.remote.api-key-header=X-Worker-Key",
                        "eventconductor.worker.remote.headers.X-Taller-Web=w",
                        "eventconductor.worker.remote.backoff-initial=1s",
                        "eventconductor.worker.remote.backoff-max=9s",
                        "eventconductor.worker.remote.reply-attempts=4",
                        "eventconductor.worker.remote.shutdown-grace=12s",
                        "eventconductor.worker.remote.connect-timeout=3s",
                        "eventconductor.worker.remote.request-timeout=8s")
                .run(context -> {
                    var properties = context.getBean(RemoteWorkerProperties.class);
                    assertThat(properties.isEnabled()).isFalse();
                    assertThat(properties.getTransport()).isEqualTo("http");
                    assertThat(properties.getUrl()).isEqualTo("https://engine");
                    assertThat(properties.getApiPath()).isEqualTo("/gw/workers");
                    assertThat(properties.getApiKey()).isEqualTo("k");
                    assertThat(properties.getApiKeyHeader()).isEqualTo("X-Worker-Key");
                    assertThat(properties.getHeaders()).containsEntry("X-Taller-Web", "w");
                    assertThat(properties.getConnectTimeout()).isEqualTo(Duration.ofSeconds(3));
                    assertThat(properties.getRequestTimeout()).isEqualTo(Duration.ofSeconds(8));
                    var settings = context.getBean(RemoteWorkerLifecycle.class).worker().settings();
                    assertThat(settings.backoffInitial()).isEqualTo(Duration.ofSeconds(1));
                    assertThat(settings.backoffMax()).isEqualTo(Duration.ofSeconds(9));
                    assertThat(settings.replyAttempts()).isEqualTo(4);
                    assertThat(settings.shutdownGrace()).isEqualTo(Duration.ofSeconds(12));
                    assertThat(context.getBean(RemoteTaskTransport.class).describe())
                            .isEqualTo("HTTP long-polling to https://engine/gw/workers");
                });
        var properties = new RemoteWorkerProperties();
        properties.setHeaders(null);
        properties.setTopics(null);
        assertThat(properties.getHeaders()).isEmpty();
        assertThat(properties.getTopics()).isEmpty();
        assertThat(properties.getHeartbeatInterval()).isNull();
    }
}
