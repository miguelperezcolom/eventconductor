package io.mateu.workflow.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The Debug Adapter Protocol's wire: messages framed by a {@code Content-Length} header, JSON bodies, one sequence
 * number per message sent. Writes are serialized; reads happen on one thread.
 */
final class Dap {

    private final InputStream in;
    private final OutputStream out;
    private final AtomicInteger seq = new AtomicInteger();

    Dap(InputStream in, OutputStream out) {
        this.in = new BufferedInputStream(in);
        this.out = out;
    }

    /** The next message, or null at the end of the stream. */
    JsonNode read() throws IOException {
        var length = -1;
        while (true) {
            var line = header();
            if (line == null) {
                return null;
            }
            if (line.isEmpty()) {
                if (length >= 0) {
                    break;
                }
                continue;
            }
            if (looksLikeHttp(line)) {
                // A web page can make the browser connect to a local port and send an HTTP request; the debugger
                // speaks DAP only, so a request line or a browser header ends the connection.
                throw new IOException("Not a DAP client (an HTTP request reached the debug port)");
            }
            var colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
                length = Integer.parseInt(line.substring(colon + 1).trim());
            }
        }
        var body = in.readNBytes(length);
        if (body.length < length) {
            throw new EOFException("DAP message cut short");
        }
        return Json.JSON.readTree(body);
    }

    /** An HTTP request line ({@code POST / HTTP/1.1}) or a header only browsers send. */
    static boolean looksLikeHttp(String line) {
        if (line.matches("[A-Z]{3,8} \\S+ HTTP/\\d(\\.\\d)?")) return true;
        var colon = line.indexOf(':');
        if (colon <= 0) return false;
        var name = line.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT);
        return name.equals("host") || name.equals("origin") || name.equals("referer") || name.startsWith("sec-fetch-")
                || name.equals("user-agent");
    }

    private String header() throws IOException {
        var line = new ByteArrayOutputStream();
        while (true) {
            var b = in.read();
            if (b < 0) {
                return line.size() == 0 ? null : line.toString(StandardCharsets.US_ASCII);
            }
            if (b == '\n') {
                var text = line.toString(StandardCharsets.US_ASCII);
                return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text;
            }
            line.write(b);
        }
    }

    synchronized void send(ObjectNode message) {
        message.put("seq", seq.incrementAndGet());
        try {
            var body = Json.JSON.writeValueAsBytes(message);
            out.write(("Content-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        } catch (IOException gone) {
            // The client went away; the session notices on its read side.
        }
    }

    void respond(JsonNode request, boolean success, String message, JsonNode body) {
        var response = Json.JSON.createObjectNode();
        response.put("type", "response");
        response.put("request_seq", request.path("seq").asInt());
        response.put("command", request.path("command").asText());
        response.put("success", success);
        if (message != null) {
            response.put("message", message);
        }
        if (body != null) {
            response.set("body", body);
        }
        send(response);
    }

    void event(String event, JsonNode body) {
        var message = Json.JSON.createObjectNode();
        message.put("type", "event");
        message.put("event", event);
        if (body != null) {
            message.set("body", body);
        }
        send(message);
    }
}
