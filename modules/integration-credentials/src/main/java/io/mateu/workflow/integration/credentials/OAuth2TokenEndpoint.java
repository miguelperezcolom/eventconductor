package io.mateu.workflow.integration.credentials;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.mateu.workflow.http.WholeAnswer;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Talks to an OAuth2 app's token endpoint: exchanges an authorization code, refreshes a token (RFC 6749 §4.1.3,
 * §6). Tells a refusal that needs a person ({@code invalid_grant}: the user revoked access, the refresh token
 * expired or was rotated away) from one that may pass (the endpoint is down, rate-limited, answers 5xx).
 * Never puts a token, a code or a client secret in an exception message.
 */
final class OAuth2TokenEndpoint {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** RFC 6749 error codes that mean "try again later" rather than "this grant is dead". */
    private static final Set<String> TRANSIENT_ERRORS = Set.of("temporarily_unavailable", "server_error", "slow_down");

    /** What a token endpoint granted. {@code expiresIn} null: the provider gave no lifetime (the token does not expire). */
    record Tokens(String accessToken, String refreshToken, Long expiresIn, String scope) {
        @Override
        public String toString() {
            return "Tokens[expiresIn=" + expiresIn + ", scope=" + scope + ", refreshToken=" + (refreshToken != null) + "]";
        }
    }

    /** The token endpoint refused, or could not be reached. {@code permanent}: retrying will not help. */
    static final class Refused extends RuntimeException {
        private final boolean permanent;
        private final String error;

        Refused(boolean permanent, String error, String message, Throwable cause) {
            super(message, cause);
            this.permanent = permanent;
            this.error = error;
        }

        boolean permanent() {
            return permanent;
        }

        /** The OAuth2 error code ({@code invalid_grant}…), or a status like {@code http_503}. */
        String error() {
            return error;
        }
    }

    /** An app's client, opened: what the token endpoint authenticates. */
    record Client(String clientId, String clientSecret) {
        @Override
        public String toString() {
            return "Client[" + clientId + "]";
        }
    }

    private final HttpClient http;

    OAuth2TokenEndpoint(HttpClient http) {
        this.http = http;
    }

    Tokens exchange(OAuth2App app, Client client, String code, String redirectUri, String codeVerifier) {
        var form = new LinkedHashMap<String, String>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirectUri);
        if (codeVerifier != null) {
            form.put("code_verifier", codeVerifier);
        }
        return call(app, client, form);
    }

    Tokens refresh(OAuth2App app, Client client, String refreshToken) {
        var form = new LinkedHashMap<String, String>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refreshToken);
        return call(app, client, form);
    }

    private Tokens call(OAuth2App app, Client client, Map<String, String> form) {
        var builder = HttpRequest.newBuilder(URI.create(app.tokenUri())).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json");
        var hasSecret = client.clientSecret() != null && !client.clientSecret().isEmpty();
        if (hasSecret && "basic".equals(app.clientAuthentication())) {
            builder.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
                    (encode(client.clientId()) + ":" + encode(client.clientSecret())).getBytes(StandardCharsets.UTF_8)));
        } else {
            form.put("client_id", client.clientId());
            if (hasSecret) {
                form.put("client_secret", client.clientSecret());
            }
        }
        var body = form.entrySet().stream().map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                .collect(Collectors.joining("&"));
        HttpResponse<String> response;
        try {
            response = WholeAnswer.send(http, builder.POST(HttpRequest.BodyPublishers.ofString(body)).build());
        } catch (java.io.IOException e) {
            throw new Refused(false, "unreachable", "the token endpoint of OAuth2 app '" + app.name()
                    + "' could not be reached (" + e.getClass().getSimpleName() + ")", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused(false, "interrupted", "interrupted while calling the token endpoint", e);
        }
        var status = response.statusCode();
        JsonNode json = null;
        try {
            json = JSON.readTree(response.body());
        } catch (Exception notJson) {
            // handled below
        }
        if (status / 100 != 2) {
            var error = json == null ? null : json.path("error").asText(null);
            var description = json == null ? null : json.path("error_description").asText(null);
            throw new Refused(permanent(status, error), error != null ? error : "http_" + status, "the token endpoint of OAuth2 app '"
                    + app.name() + "' answered " + status + (error == null ? "" : " " + error)
                    + (description == null ? "" : ": " + shorten(description)), null);
        }
        var accessToken = json == null ? null : json.path("access_token").asText(null);
        if (accessToken == null || accessToken.isBlank()) {
            throw new Refused(false, "no_access_token", "the token endpoint of OAuth2 app '" + app.name()
                    + "' answered " + status + " without an access_token", null);
        }
        var tokenType = json.path("token_type").asText("bearer");
        if (!tokenType.equalsIgnoreCase("bearer")) {
            throw new Refused(true, "unsupported_token_type", "the token endpoint of OAuth2 app '" + app.name()
                    + "' issued a '" + shorten(tokenType) + "' token; only bearer tokens are supported", null);
        }
        Long expiresIn = null;
        var expires = json.path("expires_in");
        if (expires.isNumber() || (expires.isTextual() && expires.asText().matches("\\d+"))) {
            expiresIn = expires.asLong();
        }
        var refreshToken = json.path("refresh_token").asText(null);
        return new Tokens(accessToken, refreshToken == null || refreshToken.isBlank() ? null : refreshToken, expiresIn,
                json.path("scope").asText(null));
    }

    /**
     * Whether a refusal needs a person. 400/401 are how RFC 6749 §5.2 answers a dead grant or client; anything else
     * (408, 429, 5xx, a proxy's 403) may pass.
     */
    static boolean permanent(int status, String error) {
        return (status == 400 || status == 401) && (error == null || !TRANSIENT_ERRORS.contains(error));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String shorten(String text) {
        var clean = text.replaceAll("[\\r\\n\\t]", " ");
        return clean.length() > 200 ? clean.substring(0, 200) + "…" : clean;
    }
}
