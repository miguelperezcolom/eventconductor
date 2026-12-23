package com.example.rooms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.rooms.generated.EventConductorHttpWorker;
import com.example.rooms.generated.TaskFailure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** The generated worker on the wire: what it says to the engine, which takes no reply without the lease token. */
class WorkerOverHttpTest {

    record Reply(String path, JsonNode body) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void completesWithTheLeaseTokenAndTheAttemptOfTheTask() throws Exception {
        var reply = replyOf(variables -> Map.of("nights", variables.get("asked")));

        assertTrue(reply.path().endsWith("/tasks/t-1/complete"), reply.path());
        assertEquals("lease-1", reply.body().path("leaseToken").asText());
        assertEquals(2, reply.body().path("attempt").asInt());
        assertEquals("3", reply.body().path("variables").path("nights").asText());
    }

    @Test
    void failsWithTheLeaseTokenAndTheErrorOfTheContract() throws Exception {
        var reply = replyOf(variables -> {
            throw new TaskFailure("NO_AVAILABILITY", "full", false);
        });

        assertTrue(reply.path().endsWith("/tasks/t-1/fail"), reply.path());
        assertEquals("lease-1", reply.body().path("leaseToken").asText());
        assertEquals("NO_AVAILABILITY", reply.body().path("code").asText());
        assertEquals(false, reply.body().path("retryable").asBoolean(true));
    }

    private static Reply replyOf(EventConductorHttpWorker.TaskFunction function) throws Exception {
        BlockingQueue<Reply> replies = new ArrayBlockingQueue<>(10);
        var handed = new AtomicBoolean();
        var engine = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        engine.createContext("/", exchange -> {
            var body = JSON.readTree(exchange.getRequestBody());
            var path = exchange.getRequestURI().getPath();
            var answer = "{}";
            if (path.endsWith("/activate")) {
                answer = handed.compareAndSet(false, true)
                        ? "{\"tasks\":[{\"id\":\"t-1\",\"attempt\":2,\"leaseToken\":\"lease-1\",\"variables\":{\"asked\":\"3\"}}]}"
                        : "{\"tasks\":[]}";
            } else {
                replies.add(new Reply(path, body));
            }
            var bytes = answer.getBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        engine.start();
        try (var worker = new EventConductorHttpWorker("http://127.0.0.1:" + engine.getAddress().getPort(), null, "w", "rooms",
                1, 60_000, 50, function)) {
            worker.start();
            var reply = replies.poll(10, TimeUnit.SECONDS);
            assertNotNull(reply, "the worker reported nothing");
            return reply;
        } finally {
            engine.stop(0);
        }
    }
}
