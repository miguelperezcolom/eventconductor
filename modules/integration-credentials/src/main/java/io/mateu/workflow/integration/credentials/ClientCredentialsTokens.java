package io.mateu.workflow.integration.credentials;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.http.WholeAnswer;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Access tokens for {@code oauth2-client-credentials} credentials, fetched by the store — so a worker
 * receives a bearer token and never the client secret. One cached token per credential, kept until a minute
 * before it expires; concurrent callers of an expired one wait for a single fetch.
 */
final class ClientCredentialsTokens {

    private static final ObjectMapper JSON = new ObjectMapper();

    record Token(String value, Instant expiresAt) {
    }

    private final HttpClient client;
    private final Clock clock;
    /** A token, and what it was got with: another node may have changed the credential since. */
    private record Cached(Token token, List<String> gotWith) {
    }

    private final Map<String, Cached> tokens = new ConcurrentHashMap<>();
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    ClientCredentialsTokens(HttpClient client, Clock clock) {
        this.client = client;
        this.clock = clock;
    }

    Token token(String credential, String tokenUri, String clientId, String clientSecret, String scope) {
        // A token of the secret the credential had, or of the endpoint it was at, is not this credential's any more:
        // it must not go to the hosts the credential has now.
        var with = java.util.Arrays.asList(tokenUri, fingerprint(clientId + "\n" + clientSecret), scope);
        var cached = tokens.get(credential);
        if (fresh(cached, with)) {
            return cached.token();
        }
        synchronized (locks.computeIfAbsent(credential, key -> new Object())) {
            cached = tokens.get(credential);
            if (fresh(cached, with)) {
                return cached.token();
            }
            var token = fetch(credential, tokenUri, clientId, clientSecret, scope);
            tokens.put(credential, new Cached(token, with));
            return token;
        }
    }

    void invalidate(String credential) {
        tokens.remove(credential);
    }

    private boolean fresh(Cached cached, List<String> with) {
        return cached != null && cached.gotWith().equals(with)
                && clock.instant().isBefore(cached.token().expiresAt().minusSeconds(60));
    }

    private static String fingerprint(String secret) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(secret.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Token fetch(String credential, String tokenUri, String clientId, String clientSecret, String scope) {
        var form = "grant_type=client_credentials"
                + (scope == null || scope.isBlank() ? "" : "&scope=" + URLEncoder.encode(scope, StandardCharsets.UTF_8));
        var basic = java.util.Base64.getEncoder().encodeToString((URLEncoder.encode(clientId, StandardCharsets.UTF_8) + ":"
                + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
        var request = HttpRequest.newBuilder(URI.create(tokenUri)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .header("Authorization", "Basic " + basic)
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        HttpResponse<String> response;
        try {
            response = WholeAnswer.send(client, request);
        } catch (java.io.IOException e) {
            throw new CredentialUnavailableException("UNREACHABLE", "credential '" + credential
                    + "': the token endpoint could not be reached (" + e.getMessage() + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CredentialUnavailableException("UNREACHABLE", "credential '" + credential + "': interrupted", e);
        }
        if (response.statusCode() / 100 != 2) {
            // A person has to look only when the client is not (or no longer) accepted; anything else may pass.
            var refused = OAuth2TokenEndpoint.permanent(response.statusCode(), error(response.body()));
            throw new CredentialUnavailableException(refused ? "TOKEN_REFUSED" : "UNREACHABLE", "credential '"
                    + credential + "': the token endpoint answered " + response.statusCode());
        }
        try {
            var body = JSON.readTree(response.body());
            var token = body.path("access_token").asText(null);
            if (token == null || token.isBlank()) {
                throw new CredentialUnavailableException("UNREACHABLE", "credential '" + credential
                        + "': the token endpoint's answer has no access_token");
            }
            var expiresIn = body.path("expires_in").asLong(3600);
            return new Token(token, clock.instant().plusSeconds(Math.max(expiresIn, 61)));
        } catch (java.io.IOException e) {
            // The page of a proxy, or of a maintenance: it says nothing about the secret.
            throw new CredentialUnavailableException("UNREACHABLE", "credential '" + credential
                    + "': the token endpoint's answer is not JSON", e);
        }
    }

    private static String error(String body) {
        try {
            return JSON.readTree(body).path("error").asText(null);
        } catch (java.io.IOException notJson) {
            return null;
        }
    }
}
