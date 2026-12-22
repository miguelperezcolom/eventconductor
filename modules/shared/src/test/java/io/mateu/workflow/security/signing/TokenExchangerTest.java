package io.mateu.workflow.security.signing;

import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.security.Initiator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** RFC 8693 against a fake token endpoint: what is sent, what is cached, what a refusal says. */
class TokenExchangerTest {

    HttpServer idp;
    String tokenUri;
    final List<Map<String, String>> forms = new ArrayList<>();
    final List<String> authorizations = new ArrayList<>();
    final AtomicInteger calls = new AtomicInteger();
    volatile int status = 200;
    volatile String answer = "{\"access_token\":\"orders-token-for-ana\",\"issued_token_type\":\"urn:ietf:params:oauth:token-type:access_token\",\"token_type\":\"Bearer\",\"expires_in\":300}";

    @BeforeEach
    void start() throws Exception {
        idp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        idp.createContext("/realms/acme/protocol/openid-connect/token", exchange -> {
            calls.incrementAndGet();
            var form = new LinkedHashMap<String, String>();
            for (var pair : new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8).split("&")) {
                var kv = pair.split("=", 2);
                form.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8), kv.length > 1 ? URLDecoder.decode(kv[1], StandardCharsets.UTF_8) : "");
            }
            forms.add(form);
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            var body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        idp.start();
        tokenUri = "http://127.0.0.1:" + idp.getAddress().getPort() + "/realms/acme/protocol/openid-connect/token";
    }

    @AfterEach
    void stop() {
        idp.stop(0);
    }

    @Test
    void theEnginesInitiatorTokenIsExchangedWithTheWorkersClientAsTheActorAndCached() throws Exception {
        var keys = SigningKeys.generated();
        var ana = new Initiator("user", "ana", List.of("agent"), List.of("expenses:write"), Map.of("tenant", "acme"));
        var subject = InitiatorToken.sign(keys, "https://engine.example", "https://idp/realms/acme", ana, "t-1", "p-1",
                Duration.ofMinutes(5));
        var exchanger = new TokenExchanger(tokenUri, "billing-worker", "s3cret");

        assertThat(exchanger.exchange(subject, "ana", "orders-api", List.of("orders:read"))).isEqualTo("orders-token-for-ana");
        assertThat(exchanger.exchange(subject, "ana", "orders-api", List.of("orders:read"))).isEqualTo("orders-token-for-ana");

        assertThat(calls).as("the second from the cache").hasValue(1);
        assertThat(forms.getFirst())
                .containsEntry("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange")
                .containsEntry("subject_token", subject)
                .containsEntry("subject_token_type", "urn:ietf:params:oauth:token-type:jwt")
                .containsEntry("requested_token_type", "urn:ietf:params:oauth:token-type:access_token")
                .containsEntry("audience", "orders-api")
                .containsEntry("scope", "orders:read");
        assertThat(authorizations.getFirst()).isEqualTo("Basic " + java.util.Base64.getEncoder()
                .encodeToString("billing-worker:s3cret".getBytes(StandardCharsets.UTF_8)));
        // What the identity provider verifies: the engine's signature (JWKS), iss, aud, sub = the user.
        var claims = SignedJWT.parse(subject).getJWTClaimsSet();
        assertThat(claims.getIssuer()).isEqualTo("https://engine.example");
        assertThat(claims.getSubject()).isEqualTo("ana");
        assertThat(claims.getAudience()).containsExactly("https://idp/realms/acme");
        assertThat(claims.getStringClaim("tenant")).isEqualTo("acme");
        assertThat(claims.getExpirationTime()).isNotNull();
        // Keycloak refuses a subject token without a typ claim ("token type not supported"): ID or Bearer.
        assertThat(claims.getStringClaim("typ")).isEqualTo("ID");

        // Another audience, another exchange.
        exchanger.exchange(subject, "ana", "mail-api", List.of());
        assertThat(calls).hasValue(2);
    }

    @Test
    void aRefusalSaysWhatTheIdentityProviderSaid() {
        status = 400;
        answer = "{\"error\":\"access_denied\",\"error_description\":\"Client not allowed to exchange\"}";
        var exchanger = new TokenExchanger(tokenUri, "billing-worker", "s3cret");

        assertThatThrownBy(() -> exchanger.exchange("x", "ana", "orders-api", List.of()))
                .isInstanceOfSatisfying(TokenExchanger.TokenExchangeException.class, e -> {
                    assertThat(e.status()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("access_denied").contains("Client not allowed to exchange");
                });
        assertThatThrownBy(() -> new TokenExchanger("http://127.0.0.1:1/token", "c", "s").exchange("x", "ana", "a", null))
                .isInstanceOfSatisfying(TokenExchanger.TokenExchangeException.class, e -> assertThat(e.status()).isZero());
    }

    @Test
    void thereIsNoInitiatorTokenForTheSystemOrAServiceAndAClaimCannotPoseAsTheSubject() throws Exception {
        var keys = SigningKeys.generated();
        assertThat(InitiatorToken.sign(keys, "e", "a", Initiator.SYSTEM, "t", "p", Duration.ofMinutes(1))).isNull();
        assertThat(InitiatorToken.sign(keys, "e", "a", Initiator.service("producer:billing"), "t", "p", Duration.ofMinutes(1))).isNull();
        var sneaky = new Initiator("user", "ana", List.of(), List.of(), Map.of("sub", "ceo", "iss", "https://idp", "typ", "Bearer"));
        var claims = SignedJWT.parse(InitiatorToken.sign(keys, "e", "a", sneaky, "t", "p", Duration.ofMinutes(1))).getJWTClaimsSet();
        assertThat(claims.getSubject()).isEqualTo("ana");
        assertThat(claims.getIssuer()).isEqualTo("e");
        assertThat(claims.getStringClaim("typ")).isEqualTo("ID");
    }
}
