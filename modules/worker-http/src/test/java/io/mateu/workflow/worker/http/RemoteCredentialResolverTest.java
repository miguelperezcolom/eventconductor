package io.mateu.workflow.worker.http;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RemoteCredentialResolverTest {

    HttpServer server;
    String base;
    final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/workflow/internal/credentials/", exchange -> {
            calls.incrementAndGet();
            var path = exchange.getRequestURI().getPath();
            var key = exchange.getRequestHeaders().getFirst("X-Service-Key");
            int status;
            String body;
            if (!"svc".equals(key)) {
                status = 401;
                body = "{\"detail\":\"Missing or invalid X-Service-Key\"}";
            } else if (path.endsWith("/slack/access") && "POST".equals(exchange.getRequestMethod())) {
                status = 200;
                body = "{\"name\":\"slack\",\"type\":\"bearer\",\"token\":\"xoxb\",\"hosts\":[\"slack.com\"]}";
            } else if (path.endsWith("/off/access")) {
                status = 409;
                body = "{\"reason\":\"DISABLED\",\"detail\":\"credential 'off' is disabled\"}";
            } else {
                status = 404;
                body = "{\"detail\":\"credential 'x' does not exist\"}";
            }
            var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void fetchesOnceThenCaches() {
        var resolver = new RemoteCredentialResolver(base, "svc", Duration.ofMinutes(5));
        var access = resolver.access("slack");
        assertThat(access.token()).isEqualTo("xoxb");
        assertThat(access.hosts()).containsExactly("slack.com");
        resolver.access("slack");
        assertThat(calls).hasValue(1);
        resolver.invalidate("slack");
        resolver.access("slack");
        assertThat(calls).hasValue(2);
    }

    @Test
    void refusalsCarryTheirReason() {
        var resolver = new RemoteCredentialResolver(base, "svc", Duration.ofMinutes(5));
        assertThatThrownBy(() -> resolver.access("x")).isInstanceOfSatisfying(CredentialUnavailableException.class,
                e -> assertThat(e.reason()).isEqualTo("UNKNOWN"));
        assertThatThrownBy(() -> resolver.access("off")).isInstanceOfSatisfying(CredentialUnavailableException.class,
                e -> {
                    assertThat(e.reason()).isEqualTo("DISABLED");
                    assertThat(e.retryable()).isFalse();
                });
        var wrongKey = new RemoteCredentialResolver(base, "nope", Duration.ofMinutes(5));
        assertThatThrownBy(() -> wrongKey.access("slack")).isInstanceOfSatisfying(CredentialUnavailableException.class,
                e -> assertThat(e.getMessage()).contains("service-key"));
        var down = new RemoteCredentialResolver("http://127.0.0.1:1", "svc", Duration.ofMinutes(5));
        assertThatThrownBy(() -> down.access("slack")).isInstanceOfSatisfying(CredentialUnavailableException.class,
                e -> assertThat(e.retryable()).isTrue());
    }

    /** An answer that stops halfway, behind a proxy for instance, does not hold the call that needs the credential for ever. */
    @Test
    void anAnswerThatStallsHalfwayIsGivenUp() throws Exception {
        var stalled = new java.util.concurrent.CountDownLatch(1);
        server.createContext("/stalled/", exchange -> {
            exchange.sendResponseHeaders(200, 40);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try {
                stalled.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            var resolver = new RemoteCredentialResolver(base + "stalled", "svc", Duration.ofMinutes(5));
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                    assertThatThrownBy(() -> resolver.access("slack")).isInstanceOfSatisfying(CredentialUnavailableException.class,
                            e -> assertThat(e.retryable()).isTrue()));
        } finally {
            stalled.countDown();
        }
    }
}
