package io.mateu.workflow.security.signing;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.mateu.workflow.security.Initiator;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * The engine's signed statement of who a process runs for, made to be a token-exchange subject token (RFC 8693):
 * {@code sub} is the initiator's subject, {@code iss} the engine, {@code aud} the identity provider that will
 * exchange it. Short lived. Only for a {@code user} initiator: there is nobody to act for otherwise.
 */
public final class InitiatorToken {

    public static final String TYPE = "JWT";
    /**
     * The {@code typ} claim (in the payload, not the header): what kind of token this is to the identity provider.
     * Keycloak's external token exchange refuses a subject token without one ("token type not supported") and
     * accepts {@code ID} or {@code Bearer}. {@code ID}, because the token states who the user is, as an ID token
     * does; it grants nothing by itself. Other providers ignore the claim.
     */
    public static final String TYP_CLAIM_VALUE = "ID";
    /** The registered claims an allowed claim may never overwrite. */
    static final java.util.Set<String> RESERVED = java.util.Set.of("iss", "sub", "aud", "exp", "nbf", "iat", "jti",
            "typ", "ec_type", "ec_task", "ec_proc", "roles", "scope");

    private InitiatorToken() {
    }

    /** Null when {@code initiator} is not a user. */
    public static String sign(SigningKeys keys, String issuer, String audience, Initiator initiator, String taskId,
                              String processId, Duration ttl) {
        if (initiator == null || !initiator.isUser() || initiator.subject() == null) return null;
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(initiator.subject())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(ttl)))
                .jwtID(UUID.randomUUID().toString())
                .claim("typ", TYP_CLAIM_VALUE)
                .claim("ec_type", initiator.type())
                .claim("ec_task", taskId)
                .claim("ec_proc", processId);
        if (audience != null && !audience.isBlank()) claims.audience(audience);
        if (initiator.roles() != null && !initiator.roles().isEmpty()) claims.claim("roles", initiator.roles());
        if (initiator.scopes() != null && !initiator.scopes().isEmpty()) claims.claim("scope", String.join(" ", initiator.scopes()));
        if (initiator.claims() != null) initiator.claims().forEach((k, v) -> {
            if (!k.equals(Initiator.TYPE_CLAIM) && !RESERVED.contains(k)) claims.claim(k, v);
        });
        try {
            var jwt = new SignedJWT(new JWSHeader.Builder(keys.algorithm()).keyID(keys.current().getKeyID())
                    .type(new JOSEObjectType(TYPE)).build(), claims.build());
            jwt.sign(keys.signer());
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot sign an initiator token", e);
        }
    }
}
