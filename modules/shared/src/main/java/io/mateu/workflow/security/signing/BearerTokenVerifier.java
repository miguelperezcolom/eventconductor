package io.mateu.workflow.security.signing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.ForwardedTokenCallerResolver;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;

/**
 * Verifies a bearer JWT itself (design/security-context.md, phase 2): signature against the issuer's keys, the
 * issuer, one of the accepted audiences, expiry and not-before with a clock skew. What verifies becomes the caller
 * through the usual claim names ({@code workflow.security.claims.*}); what does not is refused with the reason —
 * never read as an anonymous caller.
 */
public final class BearerTokenVerifier {

    /** A token that does not verify, and why. */
    public static final class InvalidTokenException extends RuntimeException {
        public InvalidTokenException(String message) {
            super(message);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Supplier<JWKSet> keys;
    private final String issuer;
    private final List<String> audiences;
    private final Duration clockSkew;
    private final ForwardedTokenCallerResolver claims;
    private final Clock clock;

    /**
     * @param issuer    the {@code iss} every token must carry; null accepts any (the keys still have to match)
     * @param audiences accepted {@code aud} values; empty accepts any
     */
    public BearerTokenVerifier(Supplier<JWKSet> keys, String issuer, List<String> audiences, Duration clockSkew,
                               ForwardedTokenCallerResolver claims, Clock clock) {
        this.keys = keys;
        this.issuer = issuer == null || issuer.isBlank() ? null : issuer;
        this.audiences = audiences == null ? List.of() : audiences.stream().filter(a -> a != null && !a.isBlank()).toList();
        this.clockSkew = clockSkew == null ? Duration.ofSeconds(60) : clockSkew;
        this.claims = claims;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** The caller {@code token} names; throws {@link InvalidTokenException} when it does not verify. */
    public AuthorizationContext verify(String token) {
        return verify(token, Duration.ZERO);
    }

    /**
     * As {@link #verify(String)}, accepting a token expired up to {@code grace} ago — for a token carried in a
     * queued message, which may wait in the queue past its expiry.
     */
    public AuthorizationContext verify(String token, Duration grace) {
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(token.strip());
        } catch (Exception e) {
            throw new InvalidTokenException("not a JWT");
        }
        try {
            if (!signed(jwt)) throw new InvalidTokenException("bad signature");
            var set = jwt.getJWTClaimsSet();
            if (issuer != null && !issuer.equals(set.getIssuer()))
                throw new InvalidTokenException("wrong issuer " + set.getIssuer());
            if (!audiences.isEmpty() && (set.getAudience() == null
                    || set.getAudience().stream().noneMatch(audiences::contains)))
                throw new InvalidTokenException("wrong audience " + set.getAudience());
            var now = clock.instant();
            if (set.getExpirationTime() == null) throw new InvalidTokenException("no expiry");
            if (now.isAfter(set.getExpirationTime().toInstant().plus(clockSkew).plus(grace == null ? Duration.ZERO : grace)))
                throw new InvalidTokenException("expired");
            if (set.getNotBeforeTime() != null && now.plus(clockSkew).isBefore(set.getNotBeforeTime().toInstant()))
                throw new InvalidTokenException("not valid yet");
            var caller = claims.fromPayload(JSON.readTree(set.toString()));
            if (caller == null) throw new InvalidTokenException("names nobody");
            return caller;
        } catch (InvalidTokenException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidTokenException("unreadable: " + e.getClass().getSimpleName());
        }
    }

    private boolean signed(SignedJWT jwt) throws Exception {
        var kid = jwt.getHeader().getKeyID();
        var set = keys.get();
        if (kid != null && set.getKeyByKeyId(kid) == null && keys instanceof RemoteJwks remote) {
            remote.invalidate(); // the issuer may have rotated
            set = keys.get();
        }
        for (var key : set.getKeys()) {
            if (kid != null && !kid.equals(key.getKeyID())) continue;
            JWSVerifier verifier = key instanceof RSAKey rsa ? new RSASSAVerifier(rsa)
                    : key instanceof ECKey ec ? new ECDSAVerifier(ec) : null;
            if (verifier != null && jwt.verify(verifier)) return true;
        }
        return false;
    }
}
