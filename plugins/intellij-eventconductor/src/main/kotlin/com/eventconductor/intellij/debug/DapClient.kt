package com.eventconductor.intellij.debug

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Debug Adapter Protocol's base protocol: each message is `Content-Length: <bytes>\r\n\r\n` and that many bytes of
 * UTF-8 JSON. Other headers are allowed and ignored.
 */
internal object DapFraming {
    private const val MAX = 64 * 1024 * 1024

    fun write(out: OutputStream, json: String) {
        val body = json.toByteArray(StandardCharsets.UTF_8)
        out.write("Content-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
        out.write(body)
        out.flush()
    }

    /** The next message's JSON, or null at the end of the stream (between messages). */
    fun read(input: InputStream): String? {
        var length = -1
        var sawAny = false
        while (true) {
            val line = readHeaderLine(input, sawAny) ?: return null
            sawAny = true
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) {
                length = line.substring(colon + 1).trim().toIntOrNull() ?: throw IOException("Bad DAP header: $line")
            }
        }
        if (length < 0 || length > MAX) throw IOException("DAP message without a valid Content-Length ($length)")
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) throw EOFException("DAP stream ended inside a message")
            read += n
        }
        return String(body, StandardCharsets.UTF_8)
    }

    private fun readHeaderLine(input: InputStream, inMessage: Boolean): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (!inMessage && buffer.size() == 0) return null
                throw EOFException("DAP stream ended inside a header")
            }
            if (b == '\n'.code) break
            if (buffer.size() > 8192) throw IOException("DAP header too long")
            buffer.write(b)
        }
        return buffer.toString(StandardCharsets.US_ASCII).removeSuffix("\r")
    }
}

/**
 * A small DAP client: requests answered by future, events to [onEvent], on a reader thread of its own. The adapter's
 * reverse requests (`runInTerminal`, …) are answered as unsupported. [onClosed] runs once when the stream ends.
 */
internal class DapClient(
    input: InputStream,
    private val output: OutputStream,
    private val onEvent: (event: String, body: JsonNode) -> Unit,
    private val onClosed: (Throwable?) -> Unit = {},
) : Closeable {

    class DapException(val command: String, message: String) : IOException(message)

    private val seq = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, Pair<String, CompletableFuture<JsonNode>>>()
    private val writeLock = Any()
    @Volatile private var closed = false
    private val reader = Thread({ readLoop(BufferedInputStream(input)) }, "EventConductor DAP reader").apply { isDaemon = true }

    fun start(): DapClient { reader.start(); return this }

    /** Sends [command]; the future completes with the response's `body` (an empty object when it has none). */
    fun request(command: String, arguments: JsonNode? = null): CompletableFuture<JsonNode> {
        val future = CompletableFuture<JsonNode>()
        if (closed) return future.also { it.completeExceptionally(IOException("The debugger connection is closed.")) }
        val id = seq.getAndIncrement()
        val message = MAPPER.createObjectNode().put("seq", id).put("type", "request").put("command", command)
        arguments?.let { message.set<JsonNode>("arguments", it) }
        pending[id] = command to future
        try {
            send(message)
        } catch (e: IOException) {
            pending.remove(id)
            future.completeExceptionally(e)
        }
        return future
    }

    private fun send(message: ObjectNode) {
        synchronized(writeLock) { DapFraming.write(output, MAPPER.writeValueAsString(message)) }
    }

    private fun readLoop(input: InputStream) {
        var failure: Throwable? = null
        try {
            while (true) {
                val text = DapFraming.read(input) ?: break
                val message = try { MAPPER.readTree(text) } catch (e: Exception) { continue }
                dispatch(message)
            }
        } catch (e: Throwable) {
            failure = if (closed) null else e
        } finally {
            closed = true
            val gone = IOException("The debugger connection closed.")
            pending.values.forEach { it.second.completeExceptionally(gone) }
            pending.clear()
            onClosed(failure)
        }
    }

    private fun dispatch(message: JsonNode) {
        when (message.path("type").asText()) {
            "response" -> {
                val (command, future) = pending.remove(message.path("request_seq").asInt()) ?: return
                if (message.path("success").asBoolean(false)) {
                    future.complete(message.path("body").takeIf { it.isObject } ?: MAPPER.createObjectNode())
                } else {
                    val text = message.path("body").path("error").path("format").asText("").ifEmpty { message.path("message").asText("") }
                    future.completeExceptionally(DapException(command, text.ifEmpty { "$command failed" }))
                }
            }
            "event" -> try {
                onEvent(message.path("event").asText(), message.path("body").takeIf { it.isObject } ?: MAPPER.createObjectNode())
            } catch (e: Exception) {
                // a listener's bug must not end the connection
            }
            "request" -> runCatching {
                send(MAPPER.createObjectNode().put("seq", seq.getAndIncrement()).put("type", "response")
                    .put("request_seq", message.path("seq").asInt()).put("command", message.path("command").asText())
                    .put("success", false).put("message", "not supported"))
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { output.close() }
    }

    companion object {
        val MAPPER = ObjectMapper()
    }
}
