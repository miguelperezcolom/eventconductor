package io.mateu.workflow.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class DapTest {

    static Dap dap(String wire) {
        return new Dap(new ByteArrayInputStream(wire.getBytes(StandardCharsets.UTF_8)), new ByteArrayOutputStream());
    }

    @Test
    void readsAFramedMessage() throws Exception {
        var body = "{\"seq\":1,\"type\":\"request\",\"command\":\"initialize\"}";
        var message = dap("Content-Length: " + body.length() + "\r\n\r\n" + body).read();
        assertThat(message.path("command").asText()).isEqualTo("initialize");
    }

    @Test
    void anHttpRequestFromABrowserIsNotReadAsDap() {
        var body = "{\"seq\":1,\"type\":\"request\",\"command\":\"evaluate\"}";
        var http = "POST / HTTP/1.1\r\nHost: localhost:5005\r\nOrigin: https://evil.example\r\n"
                + "Content-Type: text/plain\r\nContent-Length: " + body.length() + "\r\n\r\n" + body;
        assertThatThrownBy(() -> dap(http).read()).isInstanceOf(IOException.class);
        // a browser header alone is enough
        assertThatThrownBy(() -> dap("Sec-Fetch-Mode: no-cors\r\nContent-Length: 2\r\n\r\n{}").read())
                .isInstanceOf(IOException.class);
    }

    @Test
    void recognisesHttpLines() {
        assertThat(Dap.looksLikeHttp("GET /x HTTP/1.1")).isTrue();
        assertThat(Dap.looksLikeHttp("Host: localhost")).isTrue();
        assertThat(Dap.looksLikeHttp("Content-Length: 10")).isFalse();
        assertThat(Dap.looksLikeHttp("Content-Type: application/vscode-jsonrpc; charset=utf-8")).isFalse();
    }
}
