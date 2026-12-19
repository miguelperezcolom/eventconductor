package io.mateu.workflow.security.signing;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.VerifiedBearerCallerResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Producers sign what they send to command topics; consumers read their keys from a JWKS URL or from config. */
class ProducerSigningTest {

    @AfterEach
    void uninstall() {
        ProducerSigning.install(null);
        RequestContextHolder.resetRequestAttributes();
    }

    static String pkcs8Pem(String algorithm, Object params) throws Exception {
        var generator = KeyPairGenerator.getInstance(algorithm);
        if (params instanceof ECGenParameterSpec spec) generator.initialize(spec);
        else generator.initialize((Integer) params);
        var key = generator.generateKeyPair().getPrivate();
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(key.getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    @Test
    void onlyCommandTopicsAreSignedAndOnlyWhenASignerIsInstalled() {
        var creation = new ProcessCreationRequested("wf", "k", List.of(), null,
                new AuthorizationContext("ana", List.of(), List.of("agent"), Map.of()));
        assertThat(ProducerSigning.envelopeFor("upstream", creation)).isNull();

        var keys = SigningKeys.generated();
        ProducerSigning.install(new ProducerSigning(keys, "orders", "eventconductor", null, true));
        assertThat(ProducerSigning.current().issuer()).isEqualTo("orders");
        assertThat(ProducerSigning.current().keys()).isSameAs(keys);
        assertThat(ProducerSigning.isCommandTopic("upstream-3")).isTrue();
        assertThat(ProducerSigning.isCommandTopic("messages")).isTrue();
        assertThat(ProducerSigning.isCommandTopic("outbox")).isFalse();
        assertThat(ProducerSigning.isCommandTopic(null)).isFalse();
        assertThat(ProducerSigning.envelopeFor("outbox", creation)).isNull();

        var envelope = ProducerSigning.envelopeFor("upstream", creation);
        var verifier = new EnvelopeVerifier("eventconductor",
                List.of(new EnvelopeVerifier.Producer("orders", keys::publicJwks, true)), null, null, null);
        var result = verifier.verify(envelope, creation);
        assertThat(result.valid()).as(result.reason()).isTrue();
        assertThat(result.identity().subject()).isEqualTo("ana");

        // Without assertUsers, the producer vouches for itself only.
        var plain = new ProducerSigning(keys, "orders", "eventconductor", Duration.ofMinutes(1));
        var own = verifier.verify(plain.sign(creation), creation);
        assertThat(own.identity().subject()).isEqualTo("producer:orders");
    }

    @Test
    void keysComeFromPkcs8PemRsaOrEc() throws Exception {
        var keys = SigningKeys.configuredOrGenerated(Map.of("ec-1", pkcs8Pem("EC", new ECGenParameterSpec("secp256r1"))));
        assertThat(keys.current().getKeyID()).isEqualTo("ec-1");
        assertThat(keys.algorithm().getName()).isEqualTo("ES256");
        var rsa = SigningKeys.fromPem(Map.of("rsa-1", pkcs8Pem("RSA", 2048)));
        assertThat(rsa.algorithm().getName()).isEqualTo("RS256");
        assertThat(rsa.publicJwks().getKeys()).singleElement().satisfies(k -> assertThat(k.isPrivate()).isFalse());
        assertThatThrownBy(() -> SigningKeys.fromPem(Map.of("bad", "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(SigningKeys.configuredOrGenerated(Map.of()).current().getKeyID()).startsWith("gen-");
    }

    @Test
    void remoteJwksIsReadCachedAndReReadWhenInvalidated() throws Exception {
        var keys = SigningKeys.generated();
        var hits = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            hits.incrementAndGet();
            var body = keys.publicJwks().toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/missing", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            var base = "http://127.0.0.1:" + server.getAddress().getPort();
            var remote = new RemoteJwks(base + "/jwks", Duration.ofMinutes(5));
            assertThat(remote.get().getKeys()).singleElement()
                    .satisfies(k -> assertThat(k.getKeyID()).isEqualTo(keys.current().getKeyID()));
            remote.get();
            assertThat(hits).hasValue(1);
            // An unknown key id asks for an early fetch, but not more often than the minimum interval.
            var now = new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.parse("2026-12-19T10:00:00Z"));
            var clock = new java.time.Clock() {
                @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
                @Override public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
                @Override public java.time.Instant instant() { return now.get(); }
            };
            var paced = new RemoteJwks(base + "/jwks", Duration.ofMinutes(5), Duration.ofSeconds(10), clock);
            paced.get();
            assertThat(hits).hasValue(2);
            for (int i = 0; i < 50; i++) {
                paced.invalidate();
                paced.get();
            }
            assertThat(hits).hasValue(2);
            now.set(now.get().plusSeconds(10));
            paced.invalidate();
            paced.get();
            assertThat(hits).hasValue(3);

            assertThatThrownBy(() -> new RemoteJwks(base + "/missing", null).get())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("HTTP 404");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theAutoConfigurationInstallsASignerOnlyWhenEnabled() {
        var runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ProducerSigningAutoConfiguration.class));
        runner.run(context -> {
            assertThat(context.getBean(ProducerSigningAutoConfiguration.ProducerSigningInstaller.class).signing()).isNull();
            assertThat(ProducerSigning.current()).isNull();
        });
        runner.withPropertyValues("workflow.security.signing.enabled=true", "workflow.security.signing.issuer=orders",
                        "workflow.security.signing.audience=ec", "workflow.security.signing.ttl=2m",
                        "workflow.security.signing.assert-users=true")
                .run(context -> {
                    var properties = context.getBean(ProducerSigningAutoConfiguration.SigningProperties.class);
                    assertThat(properties.isEnabled()).isTrue();
                    assertThat(properties.getAudience()).isEqualTo("ec");
                    assertThat(properties.getTtl()).isEqualTo(Duration.ofMinutes(2));
                    assertThat(properties.isAssertUsers()).isTrue();
                    assertThat(properties.getKeys()).isEmpty();
                    assertThat(properties.issuerOr("app")).isEqualTo("orders");
                    assertThat(ProducerSigning.current()).isNotNull();
                    assertThat(ProducerSigning.current().issuer()).isEqualTo("orders");
                });
        // Closing the context takes the signer away again.
        assertThat(ProducerSigning.current()).isNull();
    }

    @Test
    void theVerifiedBearerCallerIsTheRequestAttributeTheFilterLeft() {
        var resolver = new VerifiedBearerCallerResolver();
        assertThat(resolver.current()).isNull();
        var request = new MockHttpServletRequest();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        assertThat(resolver.current()).isNull();
        var caller = new AuthorizationContext("ana", List.of(), List.of(), Map.of());
        request.setAttribute(VerifiedBearerCallerResolver.ATTRIBUTE, caller);
        assertThat(resolver.current()).isEqualTo(caller);
    }
}
