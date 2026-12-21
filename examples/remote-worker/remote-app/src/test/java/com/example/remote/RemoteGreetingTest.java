package com.example.remote;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The remote worker application as it ships, against a stand-in for the engine's worker API that hands out
 * one task of topic "greetings" and records the answer. (The real engine round trip is covered by the
 * engine's own suite, RemoteWorkerE2eTest; run engine-app with the remote-workers profile to try it by hand.)
 */
@SpringBootTest
class RemoteGreetingTest {

    static final Map<String, String> REQUESTS = new ConcurrentHashMap<>();
    static final AtomicBoolean HANDED_OUT = new AtomicBoolean();
    static final HttpServer ENGINE = engine();

    static HttpServer engine() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/workflow/api/workers/", exchange -> {
                var path = exchange.getRequestURI().getPath();
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                REQUESTS.put(path, body);
                REQUESTS.put(path + "#key", String.valueOf(exchange.getRequestHeaders().getFirst("X-Api-Key")));
                String answer = null;
                if (path.endsWith("/activate")) {
                    answer = HANDED_OUT.getAndSet(true) ? "{\"tasks\":[]}"
                            : "{\"tasks\":[{\"id\":\"t-1\",\"processId\":\"p-1\",\"workflowDefinitionId\":\"greeting\","
                            + "\"stepId\":\"greet\",\"taskId\":null,\"topic\":\"greetings\",\"variables\":{\"name\":\"Ana\"},"
                            + "\"attempt\":1,\"delivery\":1,\"leaseToken\":\"l-1\",\"deadline\":null}]}";
                }
                var bytes = answer == null ? new byte[0] : answer.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(answer == null ? 204 : 200, bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) {
                    exchange.getResponseBody().write(bytes);
                }
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void engineUrl(DynamicPropertyRegistry registry) {
        registry.add("eventconductor.worker.remote.url", () -> "http://127.0.0.1:" + ENGINE.getAddress().getPort());
        registry.add("eventconductor.worker.remote.wait", () -> "200ms");
    }

    @AfterAll
    static void stop() {
        ENGINE.stop(0);
    }

    @Test
    void theRemoteWorkerGreetsAndAnswersTheEngine() {
        await().atMost(Duration.ofSeconds(10)).until(() -> REQUESTS.containsKey("/workflow/api/workers/tasks/t-1/complete"));

        assertThat(REQUESTS.get("/workflow/api/workers/activate")).contains("\"topics\":[\"greetings\"]");
        assertThat(REQUESTS.get("/workflow/api/workers/activate#key")).isEqualTo("dev-worker-key");
        assertThat(REQUESTS.get("/workflow/api/workers/tasks/t-1/complete"))
                .isEqualTo("{\"leaseToken\":\"l-1\",\"attempt\":1,\"variables\":{\"greeting\":\"Hello, Ana!\"}}");
    }
}
