package io.mateu.workflow.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class WholeAnswerTest {

    final HttpClient client = HttpClient.newHttpClient();
    final CountDownLatch end = new CountDownLatch(1);
    HttpServer server;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/whole", exchange -> {
            exchange.sendResponseHeaders(503, 4);
            exchange.getResponseBody().write("busy".getBytes());
            exchange.close();
        });
        server.createContext("/half", exchange -> {
            exchange.sendResponseHeaders(200, 40);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            awaitTheEnd();
        });
        server.createContext("/silent", exchange -> awaitTheEnd());
        server.start();
    }

    private void awaitTheEnd() {
        try {
            end.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @AfterEach
    void stop() {
        end.countDown();
        server.stop(0);
    }

    private HttpRequest request(String path, Duration timeout) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                .timeout(timeout).build();
    }

    @Test
    void anAnswerThatIsCompleteInTimeIsReturnedWhateverItsStatus() throws Exception {
        var answer = WholeAnswer.send(client, request("/whole", Duration.ofSeconds(10)));
        assertThat(answer.statusCode()).isEqualTo(503);
        assertThat(answer.body()).isEqualTo("busy");
    }

    @Test
    void anAnswerThatStopsAfterItsHeadersTimesOutAsOneThatNeverStarts() {
        for (var path : new String[] {"/half", "/silent"}) {
            assertThatThrownBy(() -> WholeAnswer.send(client, request(path, Duration.ofMillis(500)))).as(path)
                    .isExactlyInstanceOf(HttpTimeoutException.class);
        }
    }

    @Test
    void aServerThatIsNotThereFailsAsWithTheClient() {
        server.stop(0);
        assertThatThrownBy(() -> WholeAnswer.send(client, request("/whole", Duration.ofSeconds(10))))
                .isInstanceOf(ConnectException.class);
    }

    @Test
    void anInterruptedCallerStopsWaiting() {
        Thread.currentThread().interrupt();
        assertThatThrownBy(() -> WholeAnswer.send(client, request("/half", Duration.ofSeconds(10))))
                .isInstanceOf(InterruptedException.class);
    }

    @Test
    void aRequestWithoutATimeoutIsAMistake() {
        assertThatThrownBy(() -> WholeAnswer.send(client, HttpRequest.newBuilder(URI.create("http://localhost")).build()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
