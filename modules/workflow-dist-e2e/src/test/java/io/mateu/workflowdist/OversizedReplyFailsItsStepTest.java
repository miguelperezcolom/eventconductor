package io.mateu.workflowdist;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflowdist.support.DistInfra;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.*;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An HTTP_CALL (no retries) whose response is within workflow.http.max-response-bytes (1 MiB by default) but whose
 * reply, with the document escaped as a variable, does not fit in a Kafka record. The broker is up and will never
 * take it: the step has to fail, not call the remote service again and again for ever.
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class OversizedReplyFailsItsStepTest extends OversizedRecordsSupport {

    static ConfigurableApplicationContext pod;
    static HttpServer shop;
    static final Map<String, AtomicInteger> posts = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        shop = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        shop.createContext("/orders/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            var lines = Integer.parseInt(exchange.getRequestURI().getPath().substring("/orders/".length()));
            posts.computeIfAbsent(String.valueOf(lines), k -> new AtomicInteger()).incrementAndGet();
            var body = new StringBuilder("{\"lines\":[");
            for (int i = 0; i < lines; i++) {
                body.append(i == 0 ? "" : ",").append("{\"sku\":\"A").append(i).append("\",\"ok\":\"y\"}");
            }
            var bytes = body.append("]}").toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        shop.start();
        DistInfra.ensureStarted();
        pod = DistInfra.startOrchestrator(Map.of("workflow.http.connections.shop.base-url",
                "http://127.0.0.1:" + shop.getAddress().getPort()));
        importDefinitions(pod, "oversized-order");
    }

    @AfterAll
    static void stop() {
        pod.close();
        shop.stop(0);
    }

    private void order(String key, int lines) throws Exception {
        createProcess("oversized-order", key, new Variable("orderId", key), new Variable("lines", String.valueOf(lines)));
        try {
            Awaitility.await().atMost(Duration.ofSeconds(90)).until(() -> processStatus(key)
                    .filter(s -> Set.of("COMPLETED", "ERROR").contains(s)).isPresent());
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            // asserted below
        }
        var calls = posts.getOrDefault(String.valueOf(lines), new AtomicInteger()).get();
        System.out.println("[oversized] " + key + " " + processStatus(key) + " " + stepStatuses(key) + " POSTs=" + calls);
        assertThat(calls).as("POSTs made for one order (process %s, steps %s)", processStatus(key), stepStatuses(key)).isEqualTo(1);
        assertThat(processStatus(key)).get().isIn("COMPLETED", "ERROR");
    }

    @Test
    void a_control_aSmallConfirmation() throws Exception {
        order("case-a09-small", 100);
    }

    /** 32,000 lines: about 850 KB of JSON, about 1.1 MB once it is a string inside the reply. */
    @Test
    void b_aBigConfirmation() throws Exception {
        order("case-a09-big", 32_000);
    }
}
