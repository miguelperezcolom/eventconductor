package io.mateu.workflow.security.signing;

import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import io.mateu.workflow.security.Initiator;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Checks a {@link SignedEnvelope} against the message it came with: signed by a registered producer, for this
 * audience, not expired, not seen before, about this very message. Answers who the message is from and for whom
 * — never from the message's own fields.
 *
 * <p><b>"Not seen before" is this JVM's memory.</b> The {@code jti}s are remembered in the heap of the process
 * that verified them, until they expire. Another replica, or this one after a restart, has not seen them: a
 * record copied — header and value — to a partition another replica reads, or sent again after a restart,
 * verifies again while its {@code exp} holds. Who can do that already writes to the topic, and gains one more
 * delivery of a message a registered producer really signed, for the same recipient; never a message of their
 * own. What bounds it is the envelope's lifetime (the producer's {@code workflow.security.signing.ttl}) and the
 * engine's own idempotence (a creation's idempotency key, a task report for a step already settled). A message
 * that is not idempotent by nature — a signal, a correlated message — is delivered once more.
 */
public final class EnvelopeVerifier {

    /** A producer the engine accepts messages from. */
    public record Producer(String name, Supplier<JWKSet> keys, boolean trustedToAssertUsers) {
    }

    /** The outcome: {@link #identity} when it holds, {@link #reason} when it does not. */
    public record Result(boolean valid, String reason, String producer, Initiator identity) {
        static Result refused(String reason) {
            return new Result(false, reason, null, null);
        }
    }

    private final String audience;
    private final Map<String, Producer> producers;
    private final Duration clockSkew;
    private final Function<String, Initiator> userTokens;
    private final Clock clock;
    private final ReplayWindow replays = new ReplayWindow(100_000);

    /**
     * @param userTokens verifies an end user's own token carried in an envelope (with the queue-delay grace the
     *                   caller configured); null refuses envelopes that carry one
     */
    public EnvelopeVerifier(String audience, java.util.Collection<Producer> producers, Duration clockSkew,
                            Function<String, Initiator> userTokens, Clock clock) {
        this.audience = audience;
        this.producers = new LinkedHashMap<>();
        producers.forEach(p -> this.producers.put(p.name(), p));
        this.clockSkew = clockSkew == null ? Duration.ofSeconds(30) : clockSkew;
        this.userTokens = userTokens;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /** Whether {@code producer} may assert users (and what they are for). */
    public boolean trusted(String producer) {
        var known = producer == null ? null : producers.get(producer);
        return known != null && known.trustedToAssertUsers();
    }

    public Result verify(String envelope, Object message) {
        return verify(envelope, message, null);
    }

    /**
     * @param deliveryId where this copy of the message was read from (a Kafka record's topic-partition-offset):
     *                   the same envelope read again from the same place is a redelivery — at-least-once delivery
     *                   after a rebalance or a retried batch — and passes; from anywhere else it is a replay.
     *                   Null: every second sight is a replay.
     */
    public Result verify(String envelope, Object message, String deliveryId) {
        if (envelope == null || envelope.isBlank()) return Result.refused("unsigned");
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(envelope.strip());
        } catch (Exception e) {
            return Result.refused("not a JWS");
        }
        try {
            // Its kind is part of what was signed: a task assertion or an initiator token under the same key is
            // not an envelope, whatever claims it carries.
            var typ = jwt.getHeader().getType();
            if (typ == null || !SignedEnvelope.TYPE.equalsIgnoreCase(typ.getType()))
                return Result.refused("not an envelope (typ " + (typ == null ? "missing" : typ.getType()) + ")");
            var claims = jwt.getJWTClaimsSet();
            var producer = claims.getIssuer() == null ? null : producers.get(claims.getIssuer());
            if (producer == null) return Result.refused("unknown producer '" + claims.getIssuer() + "'");
            if (!signedBy(jwt, producer)) return Result.refused("bad signature (producer " + producer.name() + ")");
            if (claims.getAudience() == null || !claims.getAudience().contains(audience))
                return Result.refused("wrong audience " + claims.getAudience());
            var now = clock.instant();
            if (claims.getExpirationTime() == null) return Result.refused("no expiry");
            var exp = claims.getExpirationTime().toInstant();
            if (now.isAfter(exp.plus(clockSkew))) return Result.refused("expired at " + exp);
            if (claims.getJWTID() == null) return Result.refused("no jti");
            var digest = claims.getStringClaim(SignedEnvelope.DIGEST);
            if (digest == null || !digest.equals(CanonicalDigest.of(message)))
                return Result.refused("digest mismatch: the message is not the one signed");
            if (!replays.firstSeen(producer.name() + "/" + claims.getJWTID(), exp.plus(clockSkew), now, deliveryId))
                return Result.refused("replayed (jti " + claims.getJWTID() + ")");
            return new Result(true, null, producer.name(), identity(claims, producer));
        } catch (UserTokenRefused e) {
            return Result.refused(e.getMessage());
        } catch (Exception e) {
            return Result.refused("unreadable envelope: " + e.getClass().getSimpleName());
        }
    }

    private Initiator identity(com.nimbusds.jwt.JWTClaimsSet claims, Producer producer) throws Exception {
        var token = claims.getStringClaim(SignedEnvelope.USER_TOKEN);
        if (token != null) {
            if (userTokens == null) throw new UserTokenRefused("carries a user token and no token verifier is configured");
            try {
                var user = userTokens.apply(token);
                if (user == null) throw new UserTokenRefused("user token not valid");
                return user;
            } catch (UserTokenRefused e) {
                throw e;
            } catch (RuntimeException e) {
                throw new UserTokenRefused("user token not valid: " + e.getMessage());
            }
        }
        var asserted = claims.getClaim(SignedEnvelope.USER);
        if (asserted != null) {
            if (!producer.trustedToAssertUsers())
                throw new UserTokenRefused("producer " + producer.name() + " may not assert users");
            var user = SignedEnvelope.fromClaim(asserted);
            if (user == null) throw new UserTokenRefused("unreadable asserted user");
            return user;
        }
        return Initiator.service("producer:" + producer.name());
    }

    private static boolean signedBy(SignedJWT jwt, Producer producer) throws Exception {
        if (signedBy(jwt, producer.keys().get())) return true;
        // A key not seen yet: the producer may have rotated. Re-read its JWKS once.
        if (producer.keys() instanceof RemoteJwks remote) {
            remote.invalidate();
            return signedBy(jwt, remote.get());
        }
        return false;
    }

    private static boolean signedBy(SignedJWT jwt, com.nimbusds.jose.jwk.JWKSet set) throws Exception {
        var kid = jwt.getHeader().getKeyID();
        for (JWK key : set.getKeys()) {
            if (kid != null && !kid.equals(key.getKeyID())) continue;
            JWSVerifier verifier = key instanceof RSAKey rsa ? new RSASSAVerifier(rsa)
                    : key instanceof ECKey ec ? new ECDSAVerifier(ec) : null;
            if (verifier != null && jwt.verify(verifier)) return true;
        }
        return false;
    }

    private static final class UserTokenRefused extends Exception {
        UserTokenRefused(String message) {
            super(message);
        }
    }

    /** Each jti once while it could still be valid; bounded, the oldest forgotten first. */
    static final class ReplayWindow {
        private final int capacity;
        private record Sight(Instant until, String deliveryId) {
        }

        private final LinkedHashMap<String, Sight> seen = new LinkedHashMap<>();

        ReplayWindow(int capacity) {
            this.capacity = capacity;
        }

        synchronized boolean firstSeen(String id, Instant until, Instant now, String deliveryId) {
            // Entries arrive roughly in expiry order: drop the expired ones at the head.
            var it = seen.entrySet().iterator();
            while (it.hasNext() && it.next().getValue().until().isBefore(now)) it.remove();
            var earlier = seen.get(id);
            if (earlier != null) return deliveryId != null && deliveryId.equals(earlier.deliveryId());
            seen.put(id, new Sight(until, deliveryId));
            while (seen.size() > capacity) seen.remove(seen.keySet().iterator().next());
            return true;
        }
    }
}
