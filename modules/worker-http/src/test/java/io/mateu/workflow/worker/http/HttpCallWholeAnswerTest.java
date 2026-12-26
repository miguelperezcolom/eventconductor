package io.mateu.workflow.worker.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/** guides/http-calls: {@code body} is "parsed when it is JSON" — and the text it was otherwise. */
class HttpCallWholeAnswerTest {

    HttpServer server;
    HttpCallHandler handler;
    volatile String answer;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            var bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var properties = new HttpWorkerProperties();
        var connection = new HttpWorkerProperties.Connection();
        connection.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.getConnections().put("local", connection);
        handler = new HttpCallHandler(properties, new SecretResolver(name -> null),
                new HostGuard(properties.getAllowedHosts(), InetAddress::getAllByName), HttpCallMetrics.NONE);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String body(String answered) throws Exception {
        answer = answered;
        var request = new ObjectMapper().readTree("""
                {"connection":"local","method":"GET","path":"/export","output":{"exported":"body"}}""");
        return String.valueOf(handler.handle(new HttpCallHandler.Input(request), null).get("exported"));
    }

    @Test
    void controlOneObjectIsParsedAndTextIsKept() throws Exception {
        assertThat(body("{\"order\":1}")).isEqualTo("{order=1}");
        assertThat(body("order 1, order 2")).isEqualTo("order 1, order 2");
    }

    @Test
    void anAnswerOfSeveralJsonLinesIsKeptWhole() throws Exception {
        assertThat(body("{\"order\":1}\n{\"order\":2}\n")).contains("1").contains("2");
    }

    @Test
    void aTextThatOnlyBeginsLikeJsonIsKeptWhole() throws Exception {
        assertThat(body("[4711] Login fails on Safari")).contains("Login fails on Safari");
    }
}
