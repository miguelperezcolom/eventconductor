package io.mateu.workflow.security.signing;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.ForwardedTokenCallerResolver;
import io.mateu.workflow.security.Initiator;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Signed messages on the engine's command topics: who sent them, for whom, once, unchanged — or refused, and why. */
class EnvelopeVerifierTest {

    static final SigningKeys BILLING = SigningKeys.generated();
    static final SigningKeys ENGINE = SigningKeys.generated();
    static final ProcessCreationRequested START = new ProcessCreationRequested("invoice", "INV-1",
            List.of(new Variable("amount", "42")), null, new AuthorizationContext("mallory", List.of(), List.of("admin")));

    static EnvelopeVerifier verifier(java.util.function.Function<String, Initiator> userTokens) {
        return new EnvelopeVerifier("eventconductor", List.of(
                new EnvelopeVerifier.Producer("billing", BILLING::publicJwks, false),
                new EnvelopeVerifier.Producer("engine", ENGINE::publicJwks, true)),
                Duration.ofSeconds(5), userTokens, Clock.systemUTC());
    }

    static String signed(SigningKeys keys, String issuer, Object message, Initiator user) {
        return SignedEnvelope.sign(keys, issuer, "eventconductor", message, user, null, Duration.ofMinutes(5));
    }

    @Test
    void aMessageFromARegisteredProducerIsTheProducerNotWhatItsFieldsClaim() {
        var result = verifier(null).verify(signed(BILLING, "billing", START, null), START);

        assertThat(result.valid()).isTrue();
        assertThat(result.producer()).isEqualTo("billing");
        assertThat(result.identity()).isEqualTo(Initiator.service("producer:billing"));
    }

    @Test
    void aTrustedProducerMayAssertTheEndUserAndAnUntrustedOneMayNot() {
        var ana = new Initiator("user", "ana", List.of("agent"), List.of(), Map.of());

        assertThat(verifier(null).verify(signed(ENGINE, "engine", START, ana), START).identity()).isEqualTo(ana);
        assertThat(verifier(null).verify(signed(BILLING, "billing", START, ana), START).reason())
                .contains("may not assert users");
    }

    @Test
    void unsignedForgedUnknownMisaddressedOrTamperedMessagesAreRefusedWithTheReason() {
        var v = verifier(null);
        assertThat(v.verify(null, START).reason()).isEqualTo("unsigned");
        assertThat(v.verify("not-a-jws", START).reason()).isEqualTo("not a JWS");
        // Signed with a key billing never registered.
        assertThat(v.verify(signed(SigningKeys.generated(), "billing", START, null), START).reason())
                .startsWith("bad signature");
        assertThat(v.verify(signed(BILLING, "nobody", START, null), START).reason()).startsWith("unknown producer");
        var elsewhere = SignedEnvelope.sign(BILLING, "billing", "other-engine", START, null, null, Duration.ofMinutes(5));
        assertThat(v.verify(elsewhere, START).reason()).startsWith("wrong audience");
        var changed = new ProcessCreationRequested("invoice", "INV-1", List.of(new Variable("amount", "4200")), null, null);
        assertThat(v.verify(signed(BILLING, "billing", START, null), changed).reason()).startsWith("digest mismatch");
    }

    @Test
    void anExpiredMessageIsRefusedAndAReplayedOneIsRefusedTheSecondTime() {
        var expired = SignedEnvelope.sign(BILLING, "billing", "eventconductor", START, null, null, Duration.ofSeconds(-60));
        assertThat(verifier(null).verify(expired, START).reason()).startsWith("expired");

        var v = verifier(null);
        var once = signed(BILLING, "billing", START, null);
        assertThat(v.verify(once, START).valid()).isTrue();
        assertThat(v.verify(once, START).reason()).startsWith("replayed");
    }

    /** A JWS of another kind under a registered key — or of no declared kind — is not an envelope. */
    @Test
    void aTokenThatIsNotAnEnvelopeIsRefusedEvenWithEveryClaimInPlace() throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer("billing").audience("eventconductor")
                .expirationTime(Date.from(Instant.now().plusSeconds(300))).jwtID("j-1")
                .claim(SignedEnvelope.DIGEST, CanonicalDigest.of(START)).build();
        for (var typ : new String[]{null, "JWT", TaskAssertion.TYPE}) {
            var header = new JWSHeader.Builder(BILLING.algorithm()).keyID(BILLING.current().getKeyID());
            if (typ != null) header.type(new com.nimbusds.jose.JOSEObjectType(typ));
            var jwt = new SignedJWT(header.build(), claims);
            jwt.sign(BILLING.signer());
            assertThat(verifier(null).verify(jwt.serialize(), START).reason()).as("typ %s", typ).startsWith("not an envelope");
        }
        var header = new JWSHeader.Builder(BILLING.algorithm()).keyID(BILLING.current().getKeyID())
                .type(new com.nimbusds.jose.JOSEObjectType(SignedEnvelope.TYPE)).build();
        var envelope = new SignedJWT(header, claims);
        envelope.sign(BILLING.signer());
        assertThat(verifier(null).verify(envelope.serialize(), START).valid()).isTrue();
    }

    /**
     * A token naming a key the engine has not seen asks for the issuer's keys again — before any signature is
     * checked, so anyone can ask. It used to be one request to the issuer per token; it is one per interval.
     */
    @Test
    void tokensNamingUnknownKeysDoNotMakeTheEngineFetchTheIssuersKeysEachTime() throws Exception {
        var published = new java.util.concurrent.atomic.AtomicReference<>(SigningKeys.generated());
        var hits = new java.util.concurrent.atomic.AtomicInteger();
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            hits.incrementAndGet();
            var bytes = published.get().publicJwks().toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            var now = new java.util.concurrent.atomic.AtomicReference<>(Instant.now());
            var clock = new Clock() {
                @Override public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
                @Override public Clock withZone(java.time.ZoneId zone) { return this; }
                @Override public Instant instant() { return now.get(); }
            };
            var jwks = new RemoteJwks("http://127.0.0.1:" + server.getAddress().getPort() + "/jwks",
                    Duration.ofMinutes(5), RemoteJwks.MIN_REFETCH, clock);
            var verifier = new BearerTokenVerifier(jwks, null, List.of(), Duration.ofSeconds(60),
                    new ForwardedTokenCallerResolver(List.of("sub"), List.of("scope"), List.of("roles")), clock);
            java.util.function.Function<SigningKeys, String> token = keys -> {
                try {
                    var jwt = new SignedJWT(new JWSHeader.Builder(keys.algorithm()).keyID(keys.current().getKeyID()).build(),
                            new JWTClaimsSet.Builder().subject("ana").expirationTime(Date.from(now.get().plusSeconds(300))).build());
                    jwt.sign(keys.signer());
                    return jwt.serialize();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
            assertThat(verifier.verify(token.apply(published.get())).subject()).isEqualTo("ana");
            assertThat(hits).hasValue(1);

            for (int i = 0; i < 50; i++) {
                var forged = token.apply(SigningKeys.generated());   // its own key, its own kid
                assertThatThrownBy(() -> verifier.verify(forged)).hasMessage("bad signature");
            }
            assertThat(hits).as("50 tokens with made-up key ids").hasValue(1);

            // A real rotation is still picked up, once the interval has passed — not after the five-minute ttl.
            var rotated = SigningKeys.generated();
            published.set(rotated);
            now.set(now.get().plus(RemoteJwks.MIN_REFETCH));
            assertThat(verifier.verify(token.apply(rotated)).subject()).isEqualTo("ana");
            assertThat(hits).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theSameRecordReadAgainIsARedeliveryNotAReplay() {
        var v = verifier(null);
        var once = signed(BILLING, "billing", START, null);

        assertThat(v.verify(once, START, "upstream-0@41").valid()).isTrue();
        assertThat(v.verify(once, START, "upstream-0@41").valid()).as("redelivered after a rebalance").isTrue();
        assertThat(v.verify(once, START, "upstream-0@97").reason()).as("produced again").startsWith("replayed");
    }

    @Test
    void anEndUsersOwnTokenIsVerifiedByTheEngineNotTakenOnTrust() {
        var withToken = SignedEnvelope.sign(BILLING, "billing", "eventconductor", START, null, "user-token",
                Duration.ofMinutes(5));
        var ana = new Initiator("user", "ana", List.of(), List.of(), Map.of());

        assertThat(verifier(token -> "user-token".equals(token) ? ana : null).verify(withToken, START).identity())
                .isEqualTo(ana);
        assertThat(verifier(token -> null).verify(withToken, START).reason()).isEqualTo("user token not valid");
        assertThat(verifier(null).verify(withToken, START).reason()).contains("no token verifier");
    }

    @Test
    void theDigestIgnoresFieldOrderAndEmptyDefaults() {
        assertThat(CanonicalDigest.of(Map.of("a", 1, "b", "x"))).isEqualTo(CanonicalDigest.of(Map.of("b", "x", "a", 1)));
        assertThat(CanonicalDigest.of(Map.of("a", 1))).isEqualTo(CanonicalDigest.of(
                new java.util.HashMap<>(Map.of("a", 1, "flag", false, "list", List.of(), "text", ""))));
        assertThat(CanonicalDigest.of(Map.of("a", 1))).isNotEqualTo(CanonicalDigest.of(Map.of("a", 2)));
    }

    @Test
    void keysComeFromPkcs8PemRsaOrEcAndAreAllPublishedPublicOnly() throws Exception {
        var rsa = new RSAKeyGenerator(2048).generate().toRSAPrivateKey();
        var ec = new ECKeyGenerator(Curve.P_256).generate().toECPrivateKey();
        var keys = SigningKeys.fromPem(new java.util.LinkedHashMap<>(Map.of("rsa-1", pem(rsa.getEncoded()))));
        var both = SigningKeys.fromPem(new java.util.LinkedHashMap<>(java.util.Map.ofEntries(
                Map.entry("ec-2", pem(ec.getEncoded())))));

        assertThat(keys.algorithm()).isEqualTo(JWSAlgorithm.RS256);
        assertThat(both.algorithm()).isEqualTo(JWSAlgorithm.ES256);
        assertThat(keys.publicJwks().getKeys()).allSatisfy(k -> assertThat(k.isPrivate()).isFalse());
        // An EC key given without its public part still verifies what it signs.
        var v = new EnvelopeVerifier("eventconductor", List.of(new EnvelopeVerifier.Producer("p", both::publicJwks, false)),
                null, null, null);
        assertThat(v.verify(signed(both, "p", START, null), START).valid()).isTrue();
        assertThatThrownBy(() -> SigningKeys.fromPem(Map.of("bad", "-----BEGIN PRIVATE KEY-----AAAA-----END PRIVATE KEY-----")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    static String pem(byte[] der) {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(der) + "\n-----END PRIVATE KEY-----";
    }

    @Test
    void aBearerTokenIsVerifiedItselfSignatureIssuerAudienceAndExpiry() throws Exception {
        var idp = new RSAKeyGenerator(2048).keyID("idp-1").generate();
        var claims = new ForwardedTokenCallerResolver(List.of("preferred_username", "sub"), List.of("scope"),
                List.of("realm_access.roles", "roles"));
        var verifier = new BearerTokenVerifier(() -> new com.nimbusds.jose.jwk.JWKSet(idp.toPublicJWK()),
                "https://idp/realms/acme", List.of("eventconductor"), Duration.ofSeconds(5), claims, Clock.systemUTC());
        java.util.function.BiFunction<JWTClaimsSet.Builder, com.nimbusds.jose.jwk.RSAKey, String> token = (b, key) -> {
            try {
                var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("idp-1").build(), b.build());
                jwt.sign(new RSASSASigner(key));
                return jwt.serialize();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        java.util.function.Supplier<JWTClaimsSet.Builder> good = () -> new JWTClaimsSet.Builder()
                .issuer("https://idp/realms/acme").audience("eventconductor").claim("preferred_username", "ana")
                .claim("roles", List.of("agent")).expirationTime(Date.from(Instant.now().plusSeconds(300)));

        assertThat(verifier.verify(token.apply(good.get(), idp)).subject()).isEqualTo("ana");
        assertThatThrownBy(() -> verifier.verify(token.apply(good.get(), new RSAKeyGenerator(2048).generate())))
                .hasMessage("bad signature");
        assertThatThrownBy(() -> verifier.verify(token.apply(good.get().issuer("https://evil"), idp)))
                .hasMessageStartingWith("wrong issuer");
        assertThatThrownBy(() -> verifier.verify(token.apply(good.get().audience("other"), idp)))
                .hasMessageStartingWith("wrong audience");
        var expired = token.apply(good.get().expirationTime(Date.from(Instant.now().minusSeconds(120))), idp);
        assertThatThrownBy(() -> verifier.verify(expired)).hasMessage("expired");
        // A token carried in a queued message gets the configured grace.
        assertThat(verifier.verify(expired, Duration.ofMinutes(10)).subject()).isEqualTo("ana");
        assertThatThrownBy(() -> verifier.verify("x.y")).hasMessage("not a JWT");
    }
}
