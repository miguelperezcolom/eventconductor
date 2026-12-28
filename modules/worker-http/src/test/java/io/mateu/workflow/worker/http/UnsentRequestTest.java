package io.mateu.workflow.worker.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.mateu.workflow.worker.api.TaskFailure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * {@code retryOn: [connect]}: a call that must not be made twice is made again only when no server can have it — and an
 * answer that is lost, once the request left, is not that.
 */
class UnsentRequestTest {

    interface Peer {
        void talk(Socket socket) throws Exception;
    }

    final HttpWorkerProperties properties = new HttpWorkerProperties();
    final List<String> received = new CopyOnWriteArrayList<>();
    final List<Socket> open = new CopyOnWriteArrayList<>();
    final AtomicInteger connections = new AtomicInteger();
    ServerSocket server;
    volatile Peer peer = socket -> { };

    @BeforeEach
    void listen() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        var listener = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    var socket = server.accept();
                    connections.incrementAndGet();
                    open.add(socket);
                    peer.talk(socket);
                } catch (Exception closed) {
                    // the next one
                }
            }
        });
        listener.setDaemon(true);
        listener.start();
    }

    @AfterEach
    void close() throws IOException {
        server.close();
        for (var socket : open) {
            socket.close();
        }
    }

    /** Reads the request up to its body, or up to the end of its headers when it has none. */
    private void read(Socket socket, String end) throws IOException {
        var text = new StringBuilder();
        for (int b = socket.getInputStream().read(); b >= 0; b = socket.getInputStream().read()) {
            text.append((char) b);
            if (text.toString().endsWith(end)) {
                break;
            }
        }
        received.add(text.toString());
    }

    private TaskFailure failure(String baseUrl, String method, String body, String retryOn) throws Exception {
        var connection = new HttpWorkerProperties.Connection();
        connection.setBaseUrl(baseUrl);
        connection.setConnectTimeout(Duration.ofSeconds(5));
        connection.setReadTimeout(Duration.ofSeconds(2));
        properties.getConnections().put("partner", connection);
        var handler = new HttpCallHandler(properties, new SecretResolver(properties.getSecrets()::get),
                new HostGuard(List.of(), InetAddress::getAllByName), null);
        var request = (ObjectNode) new ObjectMapper().readTree("{\"connection\":\"partner\",\"path\":\"/messages\"}");
        request.put("method", method);
        if (body != null) {
            request.put("body", body);
        }
        request.putArray("retryOn").add(retryOn);
        var failure = catchThrowableOfType(TaskFailure.class, () -> handler.handle(new HttpCallHandler.Input(request), null));
        assertThat(failure).isNotNull();
        assertThat(failure.code()).isEqualTo("HTTP_IO");
        return failure;
    }

    private String url(String scheme) {
        return scheme + "://127.0.0.1:" + server.getLocalPort();
    }

    @Test
    void nothingListens() throws Exception {
        server.close();
        assertThat(failure(url("http"), "POST", "hello", "connect").retryable()).isTrue();
        assertThat(failure(url("http"), "DELETE", null, "connect").retryable()).isTrue();
        assertThat(failure(url("http"), "POST", "hello", "5xx").retryable()).as("not asked for").isFalse();
    }

    @Test
    void theNameDoesNotResolve() throws Exception {
        assertThat(failure("http://partner.invalid", "POST", "hello", "connect").retryable()).isTrue();
    }

    @Test
    void theTlsHandshakeFails() throws Exception {
        peer = Socket::close;
        assertThat(failure(url("https"), "POST", "hello", "connect").retryable()).as("hung up on").isTrue();
        peer = socket -> { };
        assertThat(failure(url("https"), "POST", "hello", "connect").retryable()).as("no answer to it").isTrue();
        assertThat(connections.get()).isGreaterThanOrEqualTo(2);
    }

    @Test
    void aTokenThatCannotBeFetchedLeavesTheRequestUnsent() throws Exception {
        var oauth = new HttpWorkerProperties.AuthProfile();
        oauth.setType("oauth2-client-credentials");
        oauth.setClientId("ec");
        oauth.setClientSecret("s");
        oauth.setTokenUri(url("http") + "/token");
        properties.getAuth().put("idp", oauth);
        peer = socket -> {
            read(socket, "\r\n\r\n");
            socket.close();
        };
        var connection = new HttpWorkerProperties.Connection();
        connection.setBaseUrl(url("http"));
        connection.setAuth("idp");
        properties.getConnections().put("partner", connection);
        var handler = new HttpCallHandler(properties, new SecretResolver(properties.getSecrets()::get),
                new HostGuard(List.of(), InetAddress::getAllByName), null);
        var request = (ObjectNode) new ObjectMapper().readTree(
                "{\"connection\":\"partner\",\"path\":\"/messages\",\"method\":\"POST\",\"body\":\"hello\",\"retryOn\":[\"connect\"]}");

        var failure = catchThrowableOfType(TaskFailure.class, () -> handler.handle(new HttpCallHandler.Input(request), null));

        assertThat(failure.retryable()).isTrue();
        assertThat(received).noneMatch(sent -> sent.contains("/messages"));
    }

    @Test
    void theAnswerIsLostOnceTheRequestLeft() throws Exception {
        peer = socket -> {
            read(socket, "hello");
            socket.close();
        };
        assertThat(failure(url("http"), "POST", "hello", "connect").retryable()).as("cut").isFalse();
        assertThat(received).hasSize(1).first().asString().contains("POST /messages").endsWith("hello");

        peer = socket -> read(socket, "hello");
        assertThat(failure(url("http"), "POST", "hello", "connect").retryable()).as("no answer in time").isFalse();
        assertThat(received).hasSize(2);

        peer = socket -> read(socket, "\r\n\r\n");
        assertThat(failure(url("http"), "DELETE", null, "connect").retryable()).as("without a body").isFalse();
        assertThat(failure(url("http"), "DELETE", null, "io").retryable()).isTrue();
    }
}
