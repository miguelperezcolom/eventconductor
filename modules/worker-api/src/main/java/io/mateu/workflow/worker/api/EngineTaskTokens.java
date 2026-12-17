package io.mateu.workflow.worker.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.signing.TokenExchanger.TokenExchangeException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Asks the engine for the token ({@code POST /workflow/api/workers/token-exchange}), presenting the task's assertion
 * as proof that it holds the task: the engine checks the assertion, that the audience is one it may obtain
 * ({@code workflow.security.token-exchange.allowed-audiences}) and does the exchange with its own client. The worker
 * needs no identity-provider client of its own.
 */
public final class EngineTaskTokens implements TaskTokens {

    private static final ObjectMapper JSON = new ObjectMapper();

    private record Cached(String token, Instant until) {
    }

    private final String endpoint;
    private final String apiKey;
    private final HttpClient http;
    private final Map<String, Cached> cache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > 10_000;
        }
    };

    /** @param engineUrl the engine's base url (its worker API is at {@code /workflow/api/workers}) */
    public EngineTaskTokens(String engineUrl, String apiKey) {
        this(engineUrl, apiKey, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    public EngineTaskTokens(String engineUrl, String apiKey, HttpClient http) {
        var base = engineUrl.endsWith("/") ? engineUrl.substring(0, engineUrl.length() - 1) : engineUrl;
        this.endpoint = base + "/workflow/api/workers/token-exchange";
        this.apiKey = apiKey;
        this.http = http;
    }

    @Override
    public String tokenFor(TaskExecutionRequested task, String audience, List<String> scopes) {
        TaskTokens.requireUser(task);
        if (task.assertion() == null || task.assertion().isBlank()) {
            throw new IllegalStateException("Task " + task.taskExecutionId() + " came without the engine's assertion:"
                    + " the engine must sign tasks (workflow.security.task-assertions.enabled) to mediate tokens");
        }
        var key = task.initiator().subject() + "\u0000" + audience + "\u0000" + (scopes == null ? "" : String.join(" ", scopes));
        var now = Instant.now();
        synchronized (cache) {
            var cached = cache.get(key);
            if (cached != null && cached.until().isAfter(now)) return cached.token();
        }
        try {
            var body = new LinkedHashMap<String, Object>();
            body.put("assertion", task.assertion());
            body.put("audience", audience);
            body.put("scopes", scopes == null ? List.of() : scopes);
            var request = HttpRequest.newBuilder(URI.create(endpoint)).timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
            if (apiKey != null && !apiKey.isBlank()) request.header("X-Api-Key", apiKey);
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            var answer = JSON.readTree(response.body() == null || response.body().isBlank() ? "{}" : response.body());
            if (response.statusCode() / 100 != 2 || !answer.hasNonNull("accessToken")) {
                if (response.statusCode() == 422 && "NO_INITIATOR".equals(answer.path("code").asText())) {
                    throw new NoInitiatorException(task);
                }
                throw new TokenExchangeException(response.statusCode(), "the engine did not exchange a token ("
                        + response.statusCode() + "): " + answer.path("detail").asText(answer.path("message").asText("")));
            }
            var token = answer.get("accessToken").asText();
            var expiresIn = answer.path("expiresIn").asLong(60);
            synchronized (cache) {
                cache.put(key, new Cached(token, now.plusSeconds(Math.max(0, expiresIn - Math.min(30, expiresIn / 2)))));
            }
            return token;
        } catch (TokenExchangeException | NoInitiatorException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TokenExchangeException(0, "interrupted asking the engine for a token");
        } catch (Exception e) {
            throw new TokenExchangeException(0, "the engine could not be asked for a token: " + e.getClass().getSimpleName());
        }
    }
}
