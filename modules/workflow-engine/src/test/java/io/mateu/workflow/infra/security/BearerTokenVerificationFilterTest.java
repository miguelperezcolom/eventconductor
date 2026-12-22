package io.mateu.workflow.infra.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.EngineApiAccess;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.VerifiedBearerCallerResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The engine verifying bearer tokens itself, against an identity provider discovered from its issuer URI. */
class BearerTokenVerificationFilterTest {

    RSAKey idp;
    HttpServer server;
    String issuer;
    BearerTokenVerificationFilter filter;
    EngineBearerTokens tokens;

    @BeforeEach
    void identityProvider() throws Exception {
        idp = new RSAKeyGenerator(2048).keyID("k1").generate();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        issuer = "http://127.0.0.1:" + server.getAddress().getPort() + "/realms/acme";
        server.createContext("/realms/acme/.well-known/openid-configuration", exchange -> {
            var body = ("{\"issuer\":\"" + issuer + "\",\"jwks_uri\":\"" + issuer + "/certs\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/realms/acme/certs", exchange -> {
            var body = new com.nimbusds.jose.jwk.JWKSet(idp.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        var jwt = new SecurityContextProperties.Jwt();
        jwt.setIssuerUri(issuer);
        jwt.setAudiences(List.of("eventconductor"));
        tokens = new EngineBearerTokens(jwt, List.of("preferred_username", "sub"),
                List.of("scope"), List.of("realm_access.roles", "roles"));
        filter = new BearerTokenVerificationFilter(tokens, List.of("/workflow/api"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
        RequestContextHolder.resetRequestAttributes();
    }

    String token(String audience, Instant expiry, RSAKey key) throws Exception {
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("k1").build(),
                new JWTClaimsSet.Builder().issuer(issuer).audience(audience).claim("preferred_username", "ana")
                        .claim("roles", List.of("agent")).expirationTime(Date.from(expiry)).build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    MockHttpServletResponse call(String authorization, MockFilterChain chain) throws Exception {
        var request = new MockHttpServletRequest("POST", "/workflow/api/processes");
        if (authorization != null) request.addHeader("Authorization", authorization);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        if (chain.getRequest() != null) {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes((MockHttpServletRequest) chain.getRequest()));
        }
        return response;
    }

    @Test
    void aValidTokenIsTheCallerAndLetsTheRequestThroughTheEngineApiDoor() throws Exception {
        var chain = new MockFilterChain();
        call("Bearer " + token("eventconductor", Instant.now().plusSeconds(300), idp), chain);

        AuthorizationContext caller = VerifiedBearerCallerResolver.verifiedCaller();
        assertThat(caller.subject()).isEqualTo("ana");
        assertThat(caller.roles()).containsExactly("agent");
        // No api key, no Spring Security, not anonymous: the verified token is what lets it in.
        EngineApiAccess.verify(new MessageApiProperties(), null);
    }

    @Test
    void aForgedExpiredOrMisaddressedTokenIs401WithTheReasonNeverAnAnonymousCaller() throws Exception {
        for (var bad : List.of(token("eventconductor", Instant.now().plusSeconds(300), new RSAKeyGenerator(2048).generate()),
                token("eventconductor", Instant.now().minusSeconds(600), idp),
                token("someone-else", Instant.now().plusSeconds(300), idp), "not.a.jwt")) {
            var chain = new MockFilterChain();
            var response = call("Bearer " + bad, chain);
            assertThat(response.getStatus()).isEqualTo(401);
            assertThat(response.getHeader("WWW-Authenticate")).contains("invalid_token");
            assertThat(chain.getRequest()).as("not passed on").isNull();
        }
    }

    /** Mateu's MCP endpoint is an MCP endpoint: a token sent there is verified too, never passed on unread. */
    @Test
    void aTokenIsVerifiedOnEveryMcpEndpointIncludingMateus() throws Exception {
        var everywhere = new BearerTokenVerificationFilter(tokens, SecurityContextConfiguration.VERIFIED_PATHS);
        for (var path : List.of("/workflow/api/processes", "/mcp", "/sse", "/workflow/mcp", "/mateu/mcp")) {
            var request = new MockHttpServletRequest("POST", path);
            request.addHeader("Authorization", "Bearer not.a.jwt");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();
            everywhere.doFilter(request, response, chain);
            assertThat(response.getStatus()).as(path).isEqualTo(401);
            assertThat(chain.getRequest()).as(path).isNull();

            var good = new MockHttpServletRequest("POST", path);
            good.addHeader("Authorization", "Bearer " + token("eventconductor", Instant.now().plusSeconds(300), idp));
            var passed = new MockFilterChain();
            everywhere.doFilter(good, new MockHttpServletResponse(), passed);
            assertThat(passed.getRequest().getAttribute(VerifiedBearerCallerResolver.ATTRIBUTE)).as(path).isNotNull();
        }
    }

    @Test
    void withoutATokenTheOtherRulesStillApply() throws Exception {
        var chain = new MockFilterChain();
        call(null, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(VerifiedBearerCallerResolver.verifiedCaller()).isNull();
        assertThatThrownBy(() -> EngineApiAccess.verify(new MessageApiProperties(), null))
                .isInstanceOf(ResponseStatusException.class);
    }
}
