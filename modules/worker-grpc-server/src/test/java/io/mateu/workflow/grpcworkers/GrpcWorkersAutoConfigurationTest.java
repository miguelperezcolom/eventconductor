package io.mateu.workflow.grpcworkers;

import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GrpcWorkersAutoConfigurationTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({HttpWorkersProperties.class, MessageApiProperties.class})
    static class EngineProperties {
    }

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(GrpcWorkersAutoConfiguration.class))
            .withUserConfiguration(EngineProperties.class);

    @Test
    void offByDefault() {
        runner.run(context -> assertThat(context).doesNotHaveBean(GrpcWorkersServer.class));
    }

    @Test
    void withoutTheHttpQueueItFailsFastSayingWhy() {
        runner.withPropertyValues("workflow.workers.grpc.enabled=true")
                .run(context -> assertThat(context).getFailure().rootCause()
                        .hasMessageContaining("needs workflow.workers.http.enabled=true"));
    }

    @Test
    void propertiesBind() {
        runner.withPropertyValues("workflow.workers.grpc.port=9999", "workflow.workers.grpc.max-streams=7",
                        "workflow.workers.grpc.max-inbound-message-size=1MB", "workflow.workers.grpc.permit-keep-alive-time=5s",
                        "workflow.workers.grpc.tls.enabled=true", "workflow.workers.grpc.tls.cert-chain=/c",
                        "workflow.workers.grpc.tls.private-key=/k")
                .withConfiguration(AutoConfigurations.of(GrpcWorkersAutoConfiguration.class))
                .withUserConfiguration(Bind.class)
                .run(context -> {
                    var properties = context.getBean(GrpcWorkersProperties.class);
                    assertThat(properties.getPort()).isEqualTo(9999);
                    assertThat(properties.getMaxStreams()).isEqualTo(7);
                    assertThat(properties.getMaxInboundMessageSize().toMegabytes()).isEqualTo(1);
                    assertThat(properties.getPermitKeepAliveTime().toSeconds()).isEqualTo(5);
                    assertThat(properties.noticedWithin().toSeconds()).as("by default").isEqualTo(20);
                    assertThat(properties.getTls().isEnabled()).isTrue();
                    assertThat(properties.getTls().getCertChain()).isEqualTo("/c");
                    assertThat(properties.getTls().getPrivateKey()).isEqualTo("/k");
                    assertThat(properties.isEnabled()).isFalse();
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(GrpcWorkersProperties.class)
    static class Bind {
    }

    @Test
    void tlsNeedsItsFiles() throws Exception {
        var properties = new GrpcWorkersProperties();
        properties.setPort(0);
        properties.getTls().setEnabled(true);
        var server = new GrpcWorkersServer(properties, null, null);
        assertThatThrownBy(server::start).hasMessageContaining("tls.cert-chain");
        var missing = Files.createTempFile("missing", ".pem");
        Files.delete(missing);
        properties.getTls().setCertChain(missing.toString());
        properties.getTls().setPrivateKey(missing.toString());
        assertThatThrownBy(server::start).isInstanceOf(RuntimeException.class);
        assertThat(server.isRunning()).isFalse();
        server.stop();
    }
}
