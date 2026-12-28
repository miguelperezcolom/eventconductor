package io.mateu.workflow.integration.credentials;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A small OAuth2 provider on a local JDK HttpServer: an authorization step (simulated: {@link #consent} reads the
 * consent URL the engine built and answers what the browser would be redirected with) and a token endpoint that
 * checks the client, the redirect URI and the PKCE verifier, issues numbered tokens, rotates refresh tokens when
 * asked, and refuses a refresh token it no longer considers valid — as real providers that rotate do.
 */
public final class FakeOAuth2Provider implements AutoCloseable {

    public static final String CLIENT_ID = "client-123";
    public static final String CLIENT_SECRET = "client-secret-XYZ";

    public enum RefreshMode { OK, INVALID_GRANT, UNAVAILABLE, STALL_ONCE }

    private record Grant(String challenge, String redirectUri, String scope) {
    }

    private final HttpServer server;
    private final Map<String, Grant> codes = new ConcurrentHashMap<>();
    private final Set<String> validRefreshTokens = ConcurrentHashMap.newKeySet();
    private final AtomicInteger sequence = new AtomicInteger();
    public final AtomicInteger exchanges = new AtomicInteger();
    public final AtomicInteger refreshes = new AtomicInteger();
    /** Requests that reached the token endpoint, counted before {@link #delayMillis}. */
    public final AtomicInteger arrivals = new AtomicInteger();
    public volatile long expiresIn = 3600;
    public volatile boolean rotate = true;
    public volatile boolean issueRefreshToken = true;
    public volatile RefreshMode refreshMode = RefreshMode.OK;
    public volatile long delayMillis = 0;

    public FakeOAuth2Provider() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/token", this::token);
        server.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(8, Thread.ofPlatform().daemon().factory()));
        server.start();
    }

    public String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public String authorizationUri() {
        return base() + "/authorize";
    }

    public String tokenUri() {
        return base() + "/token";
    }

    /** What the browser would come back with after the user consents on the provider's page: code and state. */
    public Map<String, String> consent(String authorizationUrl) {
        var query = query(URI.create(authorizationUrl).getRawQuery());
        if (!CLIENT_ID.equals(query.get("client_id")) || !"code".equals(query.get("response_type"))) {
            throw new IllegalStateException("bad authorization request " + query.keySet());
        }
        var code = "code-" + sequence.incrementAndGet();
        codes.put(code, new Grant(query.get("code_challenge"), query.get("redirect_uri"), query.get("scope")));
        return Map.of("code", code, "state", query.get("state"));
    }

    /** Revokes every refresh token: the user removed the app's access. */
    public void revokeAll() {
        validRefreshTokens.clear();
    }

    public boolean isValidRefreshToken(String token) {
        return validRefreshTokens.contains(token);
    }

    private void token(HttpExchange exchange) throws IOException {
        try {
            arrivals.incrementAndGet();
            if (delayMillis > 0) {
                Thread.sleep(delayMillis);
            }
            var form = query(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            var auth = exchange.getRequestHeaders().getFirst("Authorization");
            var expected = "Basic " + Base64.getEncoder().encodeToString((CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8));
            var postAuth = CLIENT_ID.equals(form.get("client_id")) && CLIENT_SECRET.equals(form.get("client_secret"));
            if (!expected.equals(auth) && !postAuth) {
                answer(exchange, 401, "{\"error\":\"invalid_client\"}");
                return;
            }
            switch (String.valueOf(form.get("grant_type"))) {
                case "authorization_code" -> {
                    exchanges.incrementAndGet();
                    var grant = codes.remove(String.valueOf(form.get("code")));
                    if (grant == null || !grant.redirectUri().equals(form.get("redirect_uri"))
                            || (grant.challenge() != null && !grant.challenge().equals(challenge(form.get("code_verifier"))))) {
                        answer(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"bad code or verifier\"}");
                        return;
                    }
                    answer(exchange, 200, tokens(grant.scope(), true));
                }
                case "refresh_token" -> {
                    refreshes.incrementAndGet();
                    if (refreshMode == RefreshMode.UNAVAILABLE) {
                        answer(exchange, 503, "unavailable");
                        return;
                    }
                    if (refreshMode == RefreshMode.STALL_ONCE) {
                        refreshMode = RefreshMode.OK;
                        exchange.sendResponseHeaders(200, 200);
                        exchange.getResponseBody().write('{');
                        exchange.getResponseBody().flush();
                        Thread.sleep(60_000);
                    }
                    var token = form.get("refresh_token");
                    if (refreshMode == RefreshMode.INVALID_GRANT || !validRefreshTokens.contains(token)) {
                        answer(exchange, 400, "{\"error\":\"invalid_grant\",\"error_description\":\"Token has been expired or revoked.\"}");
                        return;
                    }
                    if (rotate) {
                        validRefreshTokens.remove(token);
                    }
                    answer(exchange, 200, tokens(null, rotate));
                }
                default -> answer(exchange, 400, "{\"error\":\"unsupported_grant_type\"}");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private String tokens(String scope, boolean newRefreshToken) {
        var n = sequence.incrementAndGet();
        var json = new StringBuilder("{\"access_token\":\"at-" + n + "\",\"token_type\":\"Bearer\",\"expires_in\":" + expiresIn);
        if (newRefreshToken && issueRefreshToken) {
            var refresh = "rt-" + n;
            validRefreshTokens.add(refresh);
            json.append(",\"refresh_token\":\"").append(refresh).append('"');
        }
        if (scope != null) {
            json.append(",\"scope\":\"").append(scope).append('"');
        }
        return json.append('}').toString();
    }

    private static String challenge(String verifier) {
        if (verifier == null) {
            return null;
        }
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void answer(HttpExchange exchange, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    public static Map<String, String> query(String raw) {
        var out = new LinkedHashMap<String, String>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (var pair : raw.split("&")) {
            var eq = pair.indexOf('=');
            out.put(URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8),
                    eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
