package io.mateu.workflow.webhook;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** guides/webhooks: "the body" is the event's {@code data}. transport=rest, a body holding more than one JSON value. */
class RestWebhookWholeBodyTest {

    static final ObjectMapper JSON = new ObjectMapper();
    final LinkedBlockingQueue<String> received = new LinkedBlockingQueue<>();
    HttpServer engine;
    RestWebhookPublisher publisher;

    @BeforeEach
    void anEngine() throws Exception {
        engine = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        engine.createContext("/", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        engine.start();
        var properties = new WebhookGatewayProperties.Engine();
        properties.setUrl("http://127.0.0.1:" + engine.getAddress().getPort());
        publisher = new RestWebhookPublisher(HttpClient.newHttpClient(), properties);
    }

    @AfterEach
    void stop() {
        engine.stop(0);
    }

    private String dataTheEngineGets(String contentType, String body) throws Exception {
        var endpoint = new WebhookGatewayProperties.Endpoint();
        endpoint.setType("orders.batch");
        endpoint.setSecret("s3cret");
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        publisher.publish("orders", new GenericWebhookProvider().read("shop", endpoint,
                Map.of("content-type", contentType, "x-signature-256", Signatures.hmacSha256Hex("s3cret", bytes)), bytes));
        var data = JSON.readTree(received.poll(10, TimeUnit.SECONDS)).get("data");
        return data.isTextual() ? data.asText() : data.toString();
    }

    @Test
    void controlOneJsonObjectAndPlainTextArriveWhole() throws Exception {
        assertThat(dataTheEngineGets("application/json", "{\"order\":1}")).isEqualTo("{\"order\":1}");
        assertThat(dataTheEngineGets("text/plain", "paid order 1")).isEqualTo("paid order 1");
    }

    /** A subject read from the body is read from the body as a whole, not from whatever it starts with. */
    @Test
    void aSubjectPointerNeedsABodyThatIsOneJsonValue() {
        var endpoint = new WebhookGatewayProperties.Endpoint();
        endpoint.setType("orders.batch");
        endpoint.setSecret("s3cret");
        endpoint.setSubjectPointer("/order");
        var bytes = "{\"order\":1}\n{\"order\":2}\n".getBytes(StandardCharsets.UTF_8);
        var headers = Map.of("x-signature-256", Signatures.hmacSha256Hex("s3cret", bytes));
        assertThatThrownBy(() -> new GenericWebhookProvider().read("shop", endpoint, headers, bytes))
                .isInstanceOf(WebhookRejectedException.class).hasMessageContaining("not JSON");
    }

    @Test
    void everyLineOfAJsonLinesBodyArrives() throws Exception {
        assertThat(dataTheEngineGets("application/x-ndjson", "{\"order\":1}\n{\"order\":2}\n{\"order\":3}\n"))
                .contains("\"order\":1").contains("\"order\":2").contains("\"order\":3");
    }

    @Test
    void aTextThatStartsWithANumberArrivesWhole() throws Exception {
        assertThat(dataTheEngineGets("text/plain", "4711 paid by Alba")).isEqualTo("4711 paid by Alba");
    }
}
