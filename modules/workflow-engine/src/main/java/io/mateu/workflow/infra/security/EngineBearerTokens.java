package io.mateu.workflow.infra.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.http.WholeAnswer;
import io.mateu.workflow.security.ForwardedTokenCallerResolver;
import io.mateu.workflow.security.signing.BearerTokenVerifier;
import io.mateu.workflow.security.signing.RemoteJwks;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

/**
 * The bearer tokens the engine verifies itself ({@code workflow.security.jwt.*}): with {@code issuer-uri}, the keys
 * are discovered from its OpenID configuration and every token must carry that issuer; with {@code jwk-set-uri},
 * the keys are read there. Built lazily, so an identity provider that is down at start does not stop the engine.
 */
public class EngineBearerTokens {

    private final SecurityContextProperties.Jwt properties;
    private final ForwardedTokenCallerResolver claims;
    private volatile BearerTokenVerifier verifier;

    public EngineBearerTokens(SecurityContextProperties.Jwt properties, List<String> subjectClaims,
                              List<String> scopeClaims, List<String> roleClaims) {
        this.properties = properties;
        this.claims = new ForwardedTokenCallerResolver(subjectClaims, scopeClaims, roleClaims);
    }

    public boolean configured() {
        return properties.configured();
    }

    public BearerTokenVerifier verifier() {
        var current = verifier;
        if (current == null) {
            synchronized (this) {
                if (verifier == null) {
                    var jwks = properties.getJwkSetUri() != null && !properties.getJwkSetUri().isBlank()
                            ? properties.getJwkSetUri() : discover(properties.getIssuerUri());
                    verifier = new BearerTokenVerifier(new RemoteJwks(jwks, Duration.ofMinutes(5)),
                            properties.getIssuerUri(), properties.getAudiences(), properties.getClockSkew(), claims,
                            Clock.systemUTC());
                }
                current = verifier;
            }
        }
        return current;
    }

    static String discover(String issuer) {
        var base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        try {
            var response = WholeAnswer.send(
                    HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                    HttpRequest.newBuilder(URI.create(base + "/.well-known/openid-configuration"))
                            .timeout(Duration.ofSeconds(10)).GET().build());
            var uri = new ObjectMapper().readTree(response.body()).path("jwks_uri").asText(null);
            if (uri == null) throw new IllegalStateException("no jwks_uri");
            return uri;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted discovering the keys of " + issuer, e);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot discover the keys of issuer " + issuer + ": " + e.getMessage(), e);
        }
    }
}
