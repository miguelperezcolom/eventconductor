package io.mateu.workflow.security.signing;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An OAuth 2.0 Token Exchange client (RFC 8693): trades a subject token — the engine's signed word about who a
 * process runs for ({@link InitiatorToken}) — for an access token for one audience, authenticating as this
 * application (its client credentials are the actor). The identity provider decides: it must trust the engine as
 * an issuer of subject tokens and allow this client to exchange for that audience.
 *
 * <p>Tokens are cached in memory until shortly before they expire, per subject, audience and scopes; never
 * persisted, never logged.
 */
public final class TokenExchanger {

    public static final String GRANT = "urn:ietf:params:oauth:grant-type:token-exchange";
    public static final String JWT = "urn:ietf:params:oauth:token-type:jwt";
    public static final String ACCESS_TOKEN = "urn:ietf:params:oauth:token-type:access_token";

    /** Why the identity provider would not exchange (or could not be asked). */
    public static final class TokenExchangeException extends RuntimeException {
        private final int status;

        public TokenExchangeException(int status, String message) {
            super(message);
            this.status = status;
        }

        /** The token endpoint's HTTP status; 0 when it was not reached. */
        public int status() {
            return status;
        }
    }

    private record Cached(String token, Instant until) {
    }

    /** An exchanged token and until when it is served from the cache (shortly before it expires). */
    public record Exchanged(String token, Instant usableUntil) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int CAPACITY = 10_000;

    private final String tokenUri;
    private final String clientId;
    private final String clientSecret;
    private final HttpClient http;
    private final Clock clock;
    private final Map<String, Cached> cache = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > CAPACITY;
        }
    };

    public TokenExchanger(String tokenUri, String clientId, String clientSecret) {
        this(tokenUri, clientId, clientSecret, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                Clock.systemUTC());
    }

    public TokenExchanger(String tokenUri, String clientId, String clientSecret, HttpClient http, Clock clock) {
        if (tokenUri == null || tokenUri.isBlank()) throw new IllegalArgumentException("token exchange needs a token-uri");
        this.tokenUri = tokenUri;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.http = http;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * An access token for {@code audience} on behalf of the subject of {@code subjectToken}.
     *
     * @param subjectKey who the subject is (the initiator's subject), the cache key with audience and scopes
     */
    public String exchange(String subjectToken, String subjectKey, String audience, List<String> scopes) {
        return exchangeToken(subjectToken, subjectKey, audience, scopes).token();
    }

    /** As {@link #exchange}, with until when the token may be used. */
    public Exchanged exchangeToken(String subjectToken, String subjectKey, String audience, List<String> scopes) {
        var scope = scopes == null || scopes.isEmpty() ? null : String.join(" ", scopes);
        var key = subjectKey + "\u0000" + audience + "\u0000" + (scope == null ? "" : scope);
        var now = clock.instant();
        synchronized (cache) {
            var cached = cache.get(key);
            if (cached != null && cached.until().isAfter(now)) return new Exchanged(cached.token(), cached.until());
        }
        var form = new StringBuilder()
                .append("grant_type=").append(enc(GRANT))
                .append("&subject_token=").append(enc(subjectToken))
                .append("&subject_token_type=").append(enc(JWT))
                .append("&requested_token_type=").append(enc(ACCESS_TOKEN));
        if (audience != null && !audience.isBlank()) form.append("&audience=").append(enc(audience));
        if (scope != null) form.append("&scope=").append(enc(scope));
        var request = HttpRequest.newBuilder(URI.create(tokenUri)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json");
        if (clientId != null && !clientId.isBlank()) {
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (enc(clientId) + ":" + enc(clientSecret == null ? "" : clientSecret)).getBytes(StandardCharsets.UTF_8)));
        }
        HttpResponse<String> response;
        try {
            response = http.send(request.POST(HttpRequest.BodyPublishers.ofString(form.toString())).build(),
                    HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TokenExchangeException(0, "interrupted exchanging a token");
        } catch (Exception e) {
            throw new TokenExchangeException(0, "the token endpoint could not be reached: " + e.getClass().getSimpleName());
        }
        try {
            var body = JSON.readTree(response.body() == null || response.body().isBlank() ? "{}" : response.body());
            if (response.statusCode() / 100 != 2 || !body.hasNonNull("access_token")) {
                var error = body.path("error").asText("");
                var description = body.path("error_description").asText("");
                throw new TokenExchangeException(response.statusCode(), "the identity provider refused the exchange ("
                        + response.statusCode() + (error.isBlank() ? "" : " " + error)
                        + (description.isBlank() ? "" : ": " + description) + ")");
            }
            var token = body.get("access_token").asText();
            var expiresIn = body.path("expires_in").asLong(60);
            // Kept until 30 s before it expires (or half its life, for a short one).
            var margin = Math.min(30, expiresIn / 2);
            var until = now.plusSeconds(Math.max(0, expiresIn - margin));
            synchronized (cache) {
                cache.put(key, new Cached(token, until));
            }
            return new Exchanged(token, until);
        } catch (TokenExchangeException e) {
            throw e;
        } catch (Exception e) {
            throw new TokenExchangeException(response.statusCode(), "unreadable token response");
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }
}
