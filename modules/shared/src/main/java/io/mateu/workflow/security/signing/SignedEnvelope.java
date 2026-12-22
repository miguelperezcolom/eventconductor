package io.mateu.workflow.security.signing;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.mateu.workflow.security.Initiator;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * A producer's signature over one message it sends the engine (design/security-context.md, phase 2): a compact JWS
 * carried beside the message (a Kafka record header {@value #HEADER}, a CloudEvents extension attribute
 * {@value #CLOUDEVENT_ATTRIBUTE}). It says who produced the message ({@code iss}, a producer the engine has
 * registered), for whom ({@code aud}), until when ({@code exp}), once ({@code jti}), and what it said
 * ({@code ec_dig}, a {@link CanonicalDigest} of the message). Optionally it carries the end user: their own token
 * ({@code ec_user_token}, verified by the engine) or, from a producer the engine trusts to say so, their identity
 * ({@code ec_user}).
 */
public final class SignedEnvelope {

    public static final String HEADER = "ec-auth";
    public static final String CLOUDEVENT_ATTRIBUTE = "ecauth";
    public static final String TYPE = "ec-envelope+jwt";

    public static final String DIGEST = "ec_dig";
    public static final String USER = "ec_user";
    public static final String USER_TOKEN = "ec_user_token";

    private SignedEnvelope() {
    }

    /**
     * @param user      the end user the message is for, asserted by this producer; null for none
     * @param userToken the end user's own token, for the engine to verify; null for none
     */
    public static String sign(SigningKeys keys, String issuer, String audience, Object message, Initiator user,
                              String userToken, Duration ttl) {
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(ttl)))
                .jwtID(UUID.randomUUID().toString())
                .claim(DIGEST, CanonicalDigest.of(message));
        if (user != null) claims.claim(USER, toClaim(user));
        if (userToken != null && !userToken.isBlank()) claims.claim(USER_TOKEN, userToken);
        try {
            var jwt = new SignedJWT(new JWSHeader.Builder(keys.algorithm()).keyID(keys.current().getKeyID())
                    .type(new JOSEObjectType(TYPE)).build(), claims.build());
            jwt.sign(keys.signer());
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot sign a message envelope", e);
        }
    }

    public static Map<String, Object> toClaim(Initiator user) {
        var map = new LinkedHashMap<String, Object>();
        map.put("type", user.type());
        map.put("subject", user.subject());
        map.put("roles", user.roles());
        map.put("scopes", user.scopes());
        map.put("claims", user.claims());
        return map;
    }

    @SuppressWarnings("unchecked")
    public static Initiator fromClaim(Object claim) {
        if (!(claim instanceof Map<?, ?> map) || !(map.get("subject") instanceof String subject)) return null;
        return new Initiator((String) map.get("type"), subject,
                map.get("roles") instanceof java.util.List<?> r ? (java.util.List<String>) r : null,
                map.get("scopes") instanceof java.util.List<?> s ? (java.util.List<String>) s : null,
                map.get("claims") instanceof Map<?, ?> c ? (Map<String, String>) c : null);
    }
}
