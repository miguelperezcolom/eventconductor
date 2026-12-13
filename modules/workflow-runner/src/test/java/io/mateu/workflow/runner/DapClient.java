package io.mateu.workflow.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A debugger, for tests: requests by command, responses and events as they come. */
final class DapClient implements AutoCloseable {

    private final Socket socket;
    private final Dap dap;
    private final BlockingQueue<JsonNode> responses = new LinkedBlockingQueue<>();
    private final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
    final List<JsonNode> allEvents = new java.util.concurrent.CopyOnWriteArrayList<>();   // read by the test while the reader adds

    DapClient(int port) throws Exception {
        Socket connected = null;
        for (var attempt = 0; attempt < 200 && connected == null; attempt++) {
            try {
                connected = new Socket("127.0.0.1", port);
            } catch (IOException notYet) {
                Thread.sleep(50);
            }
        }
        if (connected == null) {
            throw new IllegalStateException("No debugger listening on " + port);
        }
        socket = connected;
        dap = new Dap(socket.getInputStream(), socket.getOutputStream());
        var reader = new Thread(() -> {
            try {
                for (JsonNode message; (message = dap.read()) != null; ) {
                    if ("response".equals(message.path("type").asText())) {
                        responses.add(message);
                    } else {
                        events.add(message);
                        allEvents.add(message);
                    }
                }
            } catch (IOException ignored) {
                // closed
            }
        });
        reader.setDaemon(true);
        reader.start();
    }

    JsonNode request(String command, ObjectNode arguments) throws InterruptedException {
        var message = Json.JSON.createObjectNode().put("type", "request").put("command", command);
        if (arguments != null) {
            message.set("arguments", arguments);
        }
        dap.send(message);
        var response = responses.poll(30, TimeUnit.SECONDS);
        if (response == null) {
            throw new AssertionError("No response to " + command);
        }
        return response;
    }

    JsonNode awaitEvent(String event) throws InterruptedException {
        var deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            var next = events.poll(100, TimeUnit.MILLISECONDS);
            if (next != null && event.equals(next.path("event").asText())) {
                return next;
            }
        }
        throw new AssertionError("No '" + event + "' event");
    }

    static ObjectNode args() {
        return Json.JSON.createObjectNode();
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
