package io.mateu.workflow.worker.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.worker.api.credentials.CredentialAccess;
import io.mateu.workflow.worker.api.credentials.CredentialResolver;
import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves credentials from the engine's credential store over its internal endpoint
 * ({@code POST <engine-url>/workflow/internal/credentials/{name}/access}, header {@code X-Service-Key}) —
 * for an HTTP worker that does not run beside the engine (kafka mode, the standalone HTTP worker).
 *
 * <p>The answer is cached until shortly before it expires ({@code expiresAt} minus a minute) and at most
 * {@code cache-ttl} (default five minutes), so a rotated or revoked credential takes effect within that
 * time without a call per request.
 */
public final class RemoteCredentialResolver implements CredentialResolver {

    static final String SERVICE_KEY_HEADER = "X-Service-Key";
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .findAndRegisterModules();

    private final URI engineUrl;
    private final String serviceKey;
    private final Duration cacheTtl;
    private final HttpClient client;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(CredentialAccess access, Instant until) {
    }

    public RemoteCredentialResolver(String engineUrl, String serviceKey, Duration cacheTtl) {
        this(engineUrl, serviceKey, cacheTtl, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build(), Clock.systemUTC());
    }

    RemoteCredentialResolver(String engineUrl, String serviceKey, Duration cacheTtl, HttpClient client, Clock clock) {
        this.engineUrl = URI.create(engineUrl.endsWith("/") ? engineUrl.substring(0, engineUrl.length() - 1) : engineUrl);
        this.serviceKey = serviceKey;
        this.cacheTtl = cacheTtl == null ? Duration.ofMinutes(5) : cacheTtl;
        this.client = client;
        this.clock = clock;
    }

    @Override
    public CredentialAccess access(String name) {
        var now = clock.instant();
        var cached = cache.get(name);
        if (cached != null && now.isBefore(cached.until())) {
            return cached.access();
        }
        var fresh = fetch(name);
        var until = now.plus(cacheTtl);
        if (fresh.expiresAt() != null && fresh.expiresAt().minusSeconds(60).isBefore(until)) {
            until = fresh.expiresAt().minusSeconds(60);
        }
        if (until.isAfter(now)) {
            cache.put(name, new Cached(fresh, until));
        }
        return fresh;
    }

    /** Forgets a cached answer (a 401 with it may mean it was rotated). */
    public void invalidate(String name) {
        cache.remove(name);
    }

    private CredentialAccess fetch(String name) {
        var uri = URI.create(engineUrl + "/workflow/internal/credentials/"
                + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20") + "/access");
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10))
                .header(SERVICE_KEY_HEADER, serviceKey == null ? "" : serviceKey)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            throw new CredentialUnavailableException("UNREACHABLE", "credential '" + name
                    + "': the engine's credential endpoint could not be reached (" + e.getMessage() + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CredentialUnavailableException("UNREACHABLE", "credential '" + name + "': interrupted", e);
        }
        var status = response.statusCode();
        if (status == 200) {
            try {
                return JSON.readValue(response.body(), CredentialAccess.class);
            } catch (java.io.IOException e) {
                throw new CredentialUnavailableException("UNREACHABLE", "credential '" + name
                        + "': the engine answered something that is not a credential", e);
            }
        }
        var reason = switch (status) {
            case 404 -> "UNKNOWN";
            case 409 -> reasonFrom(response.body(), "DISABLED");
            case 401, 403 -> "FORBIDDEN";
            case 503 -> "STORE_DISABLED";
            default -> "UNREACHABLE";
        };
        var detail = detailFrom(response.body());
        throw new CredentialUnavailableException(reason, "credential '" + name + "': "
                + (detail != null ? detail : "the engine answered " + status)
                + ("FORBIDDEN".equals(reason) ? " (check workflow.http.credentials.service-key against the engine's"
                + " workflow.credentials.service-key)" : ""));
    }

    private static String reasonFrom(String body, String fallback) {
        try {
            var node = JSON.readTree(body);
            return node.hasNonNull("reason") ? node.get("reason").asText() : fallback;
        } catch (Exception notJson) {
            return fallback;
        }
    }

    private static String detailFrom(String body) {
        try {
            var node = JSON.readTree(body);
            return node.hasNonNull("detail") ? node.get("detail").asText() : null;
        } catch (Exception notJson) {
            return null;
        }
    }
}
