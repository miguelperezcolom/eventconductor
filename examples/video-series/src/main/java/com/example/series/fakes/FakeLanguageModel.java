package com.example.series.fakes;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LOCAL STAND-IN — a language model behind the OpenAI chat-completions API (deep dive 18), so LLM_CALL runs without a
 * key and sends nothing anywhere. Rules, not a model: the same request gets the same answer. A request that mentions a
 * surprise is answered badly the first time (a category the step's schema does not have), as a real model may; asked
 * again, it answers well. Point {@code workflow.llm.connections.assistant} at a provider to use a real one.
 */
@RestController
@RequestMapping("/fake/llm")
public class FakeLanguageModel {

    private final Set<String> answeredBadly = ConcurrentHashMap.newKeySet();

    @PostMapping({"/chat/completions", "/v1/chat/completions"})
    public Map<String, Object> complete(@RequestBody Map<String, Object> request) {
        return Map.of(
                "id", "chatcmpl-series",
                "object", "chat.completion",
                "created", 1_766_000_000L,
                "model", String.valueOf(request.getOrDefault("model", "demo-model")),
                "choices", List.of(Map.of(
                        "index", 0,
                        "message", Map.of("role", "assistant", "content", answer(String.valueOf(request.get("messages")))),
                        "finish_reason", "stop")),
                "usage", Map.of("prompt_tokens", 96, "completion_tokens", 14, "total_tokens", 110));
    }

    /** What the model answers to a conversation: the request's category, and whether the staff must act. */
    public String answer(String messages) {
        var text = messages.toLowerCase(Locale.ROOT);
        if (text.contains("surprise") && answeredBadly.add(text)) {
            return "{\"category\": \"party\", \"needsStaff\": \"maybe\"}";
        }
        var category = text.contains("wheelchair") ? "accessibility"
                : text.contains("baby") || text.contains("surprise") ? "family"
                : text.contains("late") ? "arrival"
                : "other";
        var needsStaff = category.equals("accessibility") || category.equals("family");
        return "{\"category\": \"" + category + "\", \"needsStaff\": " + needsStaff + "}";
    }
}
