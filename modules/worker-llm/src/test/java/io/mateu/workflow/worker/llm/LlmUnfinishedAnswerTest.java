package io.mateu.workflow.worker.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.worker.api.TaskFailure;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An answer that stops half-way, was filtered or is not there does not complete the step, says why, and is still
 * counted as spent. Through the real OpenAI client, against a server on loopback.
 */
class LlmUnfinishedAnswerTest {

    static final ObjectMapper JSON = new ObjectMapper();
    static final String SCHEMA = """
            ,"responseSchema": {"type": "object", "required": ["amount"], "properties": {"amount": {"type": "number"}}}""";

    HttpServer server;
    volatile String body;
    LlmCallHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        var connection = new LlmWorkerProperties.Connection();
        connection.setProvider("openai");
        connection.setApiKey("unused");
        connection.setModel("m");
        connection.setTimeout(Duration.ofSeconds(20));
        connection.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        var properties = new LlmWorkerProperties();
        properties.getConnections().put("desk", connection);
        handler = new LlmCallHandler(properties, new SpringAiChatModelFactory(ObservationRegistry.NOOP), null);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String answer(String text, String finish, String refusal) throws Exception {
        var message = new java.util.LinkedHashMap<String, Object>();
        message.put("role", "assistant");
        message.put("content", text);
        message.put("refusal", refusal);
        return JSON.writeValueAsString(Map.of("id", "1", "object", "chat.completion", "created", 1, "model", "m",
                "choices", List.of(Map.of("index", 0, "message", message, "finish_reason", finish)),
                "usage", Map.of("prompt_tokens", 5, "completion_tokens", 9, "total_tokens", 14)));
    }

    private Map<String, Object> call(String extra) throws Exception {
        return handler.handle(new LlmCallHandler.Input(JSON.readTree(
                "{\"connection\": \"desk\", \"prompt\": \"x\", \"outputVariable\": \"answer\"" + extra + "}")), null);
    }

    private void fails(String extra, String code, boolean retryable, String reason) {
        assertThatThrownBy(() -> call(extra)).isInstanceOfSatisfying(TaskFailure.class, failure -> {
            assertThat(failure.code()).isEqualTo(code);
            assertThat(failure.retryable()).isEqualTo(retryable);
            assertThat(failure).hasMessageContaining(reason);
        });
    }

    @Test
    void aWholeAnswerCompletes() throws Exception {
        body = answer("Dear guest, welcome.", "stop", null);
        assertThat(call("")).containsEntry("answer", "Dear guest, welcome.");
    }

    @Test
    void aTextCutAtMaxTokensIsNotTakenAsWhole() throws Exception {
        body = answer("Dear guest, your refund of", "length", null);
        fails("", "LLM_TRUNCATED", false, "charged again");
        assertThatThrownBy(() -> call("")).isInstanceOfSatisfying(TaskFailure.class, failure ->
                assertThat(failure.reported()).as("what it cost").containsKey(LlmCallHandler.USAGE_VARIABLE));
    }

    @Test
    void aFilteredOrRefusedAnswerDoesNotCompleteEmpty() throws Exception {
        body = answer("", "content_filter", null);
        fails("", "LLM_FILTERED", false, "charged again");
        fails(SCHEMA, "LLM_FILTERED", false, "charged again");
        body = answer(null, "stop", "I cannot help with that.");
        fails("", "LLM_FILTERED", false, "refused");
    }

    @Test
    void aReplyWithNoAnswerInItFails() {
        body = "{\"error\": {\"message\": \"upstream overloaded\", \"code\": 502}}";
        assertThatThrownBy(() -> call("")).isInstanceOf(TaskFailure.class);
    }

    @Test
    void aCutJsonDocumentSaysItWasCut() throws Exception {
        body = answer("{\"amount\": 12, \"note\": \"abc", "length", null);
        fails(SCHEMA, "LLM_INVALID_OUTPUT", true, "cut at maxTokens");
    }

    @Test
    void aStructuredAnswerThatIsWholeIsTakenWhereverTheModelStopped() throws Exception {
        body = answer("{\"amount\": 12}", "length", null);
        assertThat(call(SCHEMA)).containsEntry("answer", "{\"amount\":12}");
    }

    @Test
    void decimalsKeepTheirDigits() throws Exception {
        body = answer("{\"amount\": 12345678901234567.890}", "stop", null);
        assertThat(call(SCHEMA + ", \"output\": {\"amount\": \"json.amount\"}"))
                .containsEntry("answer", "{\"amount\":12345678901234567.890}")
                .containsEntry("amount", new BigDecimal("12345678901234567.890"));
    }
}
