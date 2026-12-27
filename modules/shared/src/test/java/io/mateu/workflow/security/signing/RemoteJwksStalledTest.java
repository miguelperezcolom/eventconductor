package io.mateu.workflow.security.signing;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Every request with a token goes through the keys, and they are read under a lock: a read that hangs stops them all. */
class RemoteJwksStalledTest {

    @Test
    @Timeout(60)
    void aRefreshThatStallsHalfwayLeavesEveryCallerWithTheKeysItHad() throws Exception {
        var reads = new AtomicInteger();
        var end = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/jwks", exchange -> {
            var body = "{\"keys\":[]}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            if (reads.incrementAndGet() == 1) {
                exchange.getResponseBody().write(body);
            } else {
                exchange.getResponseBody().write(body, 0, 5);
                exchange.getResponseBody().flush();
                try {
                    end.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            exchange.close();
        });
        server.start();
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var jwks = new RemoteJwks("http://127.0.0.1:" + server.getAddress().getPort() + "/jwks", Duration.ZERO);
            var had = jwks.get();
            try {
                var first = CompletableFuture.supplyAsync(jwks::get, callers);
                var second = CompletableFuture.supplyAsync(jwks::get, callers);
                assertThat(first.get(20, TimeUnit.SECONDS)).isSameAs(had);
                assertThat(second.get(20, TimeUnit.SECONDS)).isSameAs(had);
                assertThat(reads).as("the second caller does not wait for a read of its own").hasValue(2);
            } finally {
                end.countDown();
            }
        } finally {
            server.stop(0);
        }
    }
}
