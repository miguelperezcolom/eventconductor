package io.mateu.workflow.infra.security;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.signing.SigningKeys;
import io.mateu.workflow.security.signing.TaskAssertion;

import java.time.Duration;

/**
 * Signs every task the engine dispatches ({@code workflow.security.task-assertions.*}, on by default): the last
 * thing done to a task before it leaves — after its initiator is stamped and its sensitive variables sealed — so a
 * worker on any transport can check it is one the engine sent, for it, unchanged. An HTTP or gRPC task is signed
 * again when it is leased, so a task that waited in the queue still gets a fresh assertion.
 */
public class TaskAssertions {

    private final boolean enabled;
    private final SigningKeys keys;
    private final String issuer;
    private final Duration ttl;

    /** Initiator tokens ({@code workflow.security.initiator-tokens.*}): off unless enabled. */
    private boolean initiatorTokens;
    private String initiatorTokenAudience;
    private Duration initiatorTokenTtl = Duration.ofMinutes(15);

    public TaskAssertions(boolean enabled, SigningKeys keys, String issuer, Duration ttl) {
        this.enabled = enabled;
        this.keys = keys;
        this.issuer = issuer;
        this.ttl = ttl == null ? Duration.ofHours(24) : ttl;
    }

    /** Also sends a user initiator's {@link io.mateu.workflow.security.signing.InitiatorToken} with every task. */
    public TaskAssertions withInitiatorTokens(String audience, Duration ttl) {
        this.initiatorTokens = true;
        this.initiatorTokenAudience = audience;
        this.initiatorTokenTtl = ttl == null ? Duration.ofMinutes(15) : ttl;
        return this;
    }

    /** {@code task} with its initiator token, when they are on and it runs for a user. */
    public TaskExecutionRequested withInitiatorToken(TaskExecutionRequested task) {
        if (!initiatorTokens || task.initiator() == null || !task.initiator().isUser()) return task;
        return task.withInitiatorToken(io.mateu.workflow.security.signing.InitiatorToken.sign(keys, issuer,
                initiatorTokenAudience, task.initiator(), task.taskExecutionId(), task.processId(), initiatorTokenTtl));
    }

    /** {@code event} signed for the workers of {@code topic}, when it is a task and assertions are on. */
    @SuppressWarnings("unchecked")
    public <E> E sign(E event, String topic) {
        if (!(event instanceof TaskExecutionRequested original)) return event;
        var task = withInitiatorToken(original);
        if (!enabled) return (E) task;
        return (E) task.withAssertion(TaskAssertion.sign(keys, issuer, topic, task, ttl));
    }

    /** The assertion for {@code task}, leased to the workers of {@code topic}. */
    public String assertionFor(TaskExecutionRequested task, String topic) {
        return enabled ? TaskAssertion.sign(keys, issuer, topic, task, ttl) : null;
    }

    public boolean enabled() {
        return enabled || initiatorTokens;
    }
}
