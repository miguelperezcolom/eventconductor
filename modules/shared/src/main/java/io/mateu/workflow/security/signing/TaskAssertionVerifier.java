package io.mateu.workflow.security.signing;

import com.nimbusds.jose.JWSVerifier;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.SignedJWT;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A worker's check that a task is one the engine dispatched (design/security-context.md, phase 3), on every
 * transport: its {@link TaskAssertion} must verify against the engine's keys, be the engine's ({@code iss}), for
 * one of this worker's topics ({@code aud}, when the worker names them), unexpired, and about exactly this task.
 *
 * <p>{@link Mode#OFF} checks nothing; {@link Mode#WARN} logs what would be refused and runs it; {@link Mode#ENFORCE}
 * refuses it: the dispatcher reports a final ({@code [non-retryable] TASK_ASSERTION_INVALID}) failure and runs
 * nothing. A task already done by this worker that arrives again with the same assertion is a replay: it is not
 * run again (a redelivery of a finished task needs no second run either).
 */
public final class TaskAssertionVerifier {

    public enum Mode { OFF, WARN, ENFORCE }

    public enum Outcome { VALID, INVALID, ALREADY_DONE }

    public record Result(Outcome outcome, String reason, String jti) {
        public boolean valid() {
            return outcome == Outcome.VALID;
        }

        static Result invalid(String reason) {
            return new Result(Outcome.INVALID, reason, null);
        }
    }

    public static final String CODE = "TASK_ASSERTION_INVALID";

    private final Mode mode;
    private final Supplier<JWKSet> engineKeys;
    private final String issuer;
    private final Set<String> audiences;
    private final Duration clockSkew;
    private final Clock clock;
    private final LinkedHashMap<String, Instant> done = new LinkedHashMap<>();
    private static final int DONE_CAPACITY = 100_000;

    /**
     * @param issuer    the engine's issuer the assertion must name; null accepts any issuer signed by these keys
     * @param audiences this worker's topics; empty accepts any audience
     */
    public TaskAssertionVerifier(Mode mode, Supplier<JWKSet> engineKeys, String issuer, Collection<String> audiences,
                                 Duration clockSkew, Clock clock) {
        this.mode = mode == null ? Mode.OFF : mode;
        this.engineKeys = engineKeys;
        this.issuer = issuer == null || issuer.isBlank() ? null : issuer;
        this.audiences = audiences == null ? Set.of() : Set.copyOf(audiences);
        this.clockSkew = clockSkew == null ? Duration.ofSeconds(30) : clockSkew;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public Mode mode() {
        return mode;
    }

    public Result verify(TaskExecutionRequested task) {
        var assertion = task.assertion();
        if (assertion == null || assertion.isBlank()) return Result.invalid("unsigned");
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(assertion.strip());
        } catch (Exception e) {
            return Result.invalid("not a JWS");
        }
        try {
            if (!signed(jwt)) return Result.invalid("bad signature");
            var claims = jwt.getJWTClaimsSet();
            if (issuer != null && !issuer.equals(claims.getIssuer())) return Result.invalid("wrong issuer " + claims.getIssuer());
            if (!audiences.isEmpty() && (claims.getAudience() == null
                    || claims.getAudience().stream().noneMatch(audiences::contains)))
                return Result.invalid("not for this worker (aud " + claims.getAudience() + ")");
            if (claims.getExpirationTime() == null) return Result.invalid("no expiry");
            var exp = claims.getExpirationTime().toInstant();
            var now = clock.instant();
            if (now.isAfter(exp.plus(clockSkew))) return Result.invalid("expired at " + exp);
            if (!java.util.Objects.equals(task.taskExecutionId(), claims.getSubject()))
                return Result.invalid("for another task (" + claims.getSubject() + ")");
            if (!TaskAssertion.digestOf(task).equals(claims.getStringClaim(TaskAssertion.DIGEST)))
                return Result.invalid("digest mismatch: the task is not the one the engine signed");
            var jti = claims.getJWTID();
            if (jti == null) return Result.invalid("no jti");
            synchronized (done) {
                if (done.containsKey(jti)) return new Result(Outcome.ALREADY_DONE, "replayed: already done", jti);
            }
            return new Result(Outcome.VALID, null, jti);
        } catch (Exception e) {
            return Result.invalid("unreadable assertion: " + e.getClass().getSimpleName());
        }
    }

    /** What a valid assertion proves on its own, without the task: which task, which process, for whom. */
    public record Proof(String taskId, String processId, io.mateu.workflow.security.Initiator initiator) {
    }

    /**
     * Checks {@code assertion} is the engine's (signature, issuer) and unexpired, and says what it proves — for the
     * engine, when a worker presents it (engine-mediated token exchange).
     *
     * @throws IllegalArgumentException with the reason when it does not verify
     */
    public static Proof proofOf(String assertion, Supplier<JWKSet> engineKeys, String issuer, Duration clockSkew) {
        if (assertion == null || assertion.isBlank()) throw new IllegalArgumentException("no assertion");
        try {
            var jwt = SignedJWT.parse(assertion.strip());
            if (!signedBy(jwt, engineKeys.get())) throw new IllegalArgumentException("bad signature");
            var claims = jwt.getJWTClaimsSet();
            if (issuer != null && !issuer.equals(claims.getIssuer())) throw new IllegalArgumentException("wrong issuer");
            var exp = claims.getExpirationTime();
            if (exp == null || Instant.now().isAfter(exp.toInstant().plus(clockSkew == null ? Duration.ZERO : clockSkew)))
                throw new IllegalArgumentException("expired");
            return new Proof(claims.getSubject(), claims.getStringClaim(TaskAssertion.PROCESS),
                    SignedEnvelope.fromClaim(claims.getClaim(TaskAssertion.INITIATOR)));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("unreadable assertion");
        }
    }

    /** The task with this assertion was done (answered): seeing it again is a replay, until it would have expired. */
    public void done(String jti) {
        if (jti == null) return;
        var now = clock.instant();
        synchronized (done) {
            var it = done.entrySet().iterator();
            while (it.hasNext() && it.next().getValue().isBefore(now)) it.remove();
            done.put(jti, now.plus(Duration.ofDays(1)));
            while (done.size() > DONE_CAPACITY) done.remove(done.keySet().iterator().next());
        }
    }

    private boolean signed(SignedJWT jwt) throws Exception {
        if (signedBy(jwt, engineKeys.get())) return true;
        if (engineKeys instanceof RemoteJwks remote) {
            remote.invalidate();
            return signedBy(jwt, remote.get());
        }
        return false;
    }

    private static boolean signedBy(SignedJWT jwt, JWKSet set) throws Exception {
        var kid = jwt.getHeader().getKeyID();
        for (JWK key : set.getKeys()) {
            if (kid != null && !kid.equals(key.getKeyID())) continue;
            JWSVerifier verifier = key instanceof RSAKey rsa ? new RSASSAVerifier(rsa)
                    : key instanceof ECKey ec ? new ECDSAVerifier(ec) : null;
            if (verifier != null && jwt.verify(verifier)) return true;
        }
        return false;
    }
}
