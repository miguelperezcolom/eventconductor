package io.mateu.workflow.infra.security;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.InitiatorToken;
import io.mateu.workflow.security.signing.SigningKeys;
import io.mateu.workflow.security.signing.TaskAssertionVerifier;
import io.mateu.workflow.security.signing.TokenExchanger;

import java.time.Duration;
import java.util.List;
import java.util.Set;

/**
 * The engine getting a token on behalf of a task's initiator (design/security-context.md, phase 4,
 * engine-mediated): a worker presents the task's assertion, the engine checks it is its own and still valid, that
 * the process runs for a user and that the audience is one it may obtain, then exchanges an initiator token it signs
 * with its own client ({@code workflow.security.token-exchange.*}). Workers embedded in the engine use it in
 * process (worker-embedded adapts it). A task this node knows has ended (completed, failed, timed out, cancelled)
 * gets no token, however long its assertion is still valid.
 */
public class WorkerTokenExchange {

    /** Why the engine would not exchange: an HTTP status and a code for the worker. */
    public static final class Refused extends RuntimeException {
        private final int status;
        private final String code;

        public Refused(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    public record Token(String accessToken, long expiresIn) {
    }

    private final TokenExchanger exchanger;
    private final SigningKeys keys;
    private final String issuer;
    private final String subjectAudience;
    private final Duration subjectTtl;
    private final Set<String> allowedAudiences;

    public WorkerTokenExchange(TokenExchanger exchanger, SigningKeys keys, String issuer, String subjectAudience,
                               Duration subjectTtl, java.util.Collection<String> allowedAudiences) {
        this.exchanger = exchanger;
        this.keys = keys;
        this.issuer = issuer;
        this.subjectAudience = subjectAudience;
        this.subjectTtl = subjectTtl == null ? Duration.ofMinutes(5) : subjectTtl;
        this.allowedAudiences = allowedAudiences == null ? Set.of() : Set.copyOf(allowedAudiences);
    }

    /** Whether a task has ended (by its step execution id); nothing has, until {@link #withFinishedTasks} says how to tell. */
    private java.util.function.Predicate<String> finished = taskId -> false;

    /**
     * The same exchange, refusing a task {@code finished} says has ended: an assertion lives as long as a task
     * may take (24 h by default), which is far longer than most tasks do, and a token for the initiator is for
     * the work in hand — not for whoever still holds the assertion once the step is answered or cancelled.
     */
    public WorkerTokenExchange withFinishedTasks(java.util.function.Predicate<String> finished) {
        this.finished = finished == null ? taskId -> false : finished;
        return this;
    }

    /** A token for {@code audience} on behalf of the initiator of the task {@code assertion} proves. */
    public Token exchange(String assertion, String audience, List<String> scopes) {
        if (audience == null || audience.isBlank()) throw new Refused(400, "BAD_REQUEST", "audience is required");
        if (!allowedAudiences.contains(audience)) {
            throw new Refused(403, "AUDIENCE_NOT_ALLOWED", "The engine may not obtain tokens for '" + audience
                    + "': list it in workflow.security.token-exchange.allowed-audiences");
        }
        TaskAssertionVerifier.Proof proof;
        try {
            proof = TaskAssertionVerifier.proofOf(assertion, keys::publicJwks, issuer, Duration.ofSeconds(30));
        } catch (IllegalArgumentException e) {
            throw new Refused(401, "TASK_ASSERTION_INVALID", "The task's assertion was refused: " + e.getMessage());
        }
        if (proof.taskId() != null && finished.test(proof.taskId())) {
            throw new Refused(409, "TASK_FINISHED", "Task " + proof.taskId() + " has ended: a token on behalf of its"
                    + " initiator is only given while the task is running");
        }
        var initiator = proof.initiator();
        if (initiator == null || !initiator.isUser()) {
            throw new Refused(422, "NO_INITIATOR", "Task " + proof.taskId() + " runs for no user: there is nobody to"
                    + " get a token on behalf of");
        }
        var subjectToken = InitiatorToken.sign(keys, issuer, subjectAudience, initiator, proof.taskId(),
                proof.processId(), subjectTtl);
        try {
            var token = exchanger.exchangeToken(subjectToken, initiator.subject(), audience, scopes);
            return new Token(token.token(), Math.max(0, java.time.Duration.between(java.time.Instant.now(),
                    token.usableUntil()).toSeconds()));
        } catch (TokenExchanger.TokenExchangeException e) {
            throw new Refused(502, "TOKEN_EXCHANGE_FAILED", e.getMessage());
        }
    }
}
