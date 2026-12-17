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

    public TaskAssertions(boolean enabled, SigningKeys keys, String issuer, Duration ttl) {
        this.enabled = enabled;
        this.keys = keys;
        this.issuer = issuer;
        this.ttl = ttl == null ? Duration.ofHours(24) : ttl;
    }

    /** {@code event} signed for the workers of {@code topic}, when it is a task and assertions are on. */
    @SuppressWarnings("unchecked")
    public <E> E sign(E event, String topic) {
        if (!enabled || !(event instanceof TaskExecutionRequested task)) return event;
        return (E) task.withAssertion(TaskAssertion.sign(keys, issuer, topic, task, ttl));
    }

    /** The assertion for {@code task}, leased to the workers of {@code topic}. */
    public String assertionFor(TaskExecutionRequested task, String topic) {
        return TaskAssertion.sign(keys, issuer, topic, task, ttl);
    }

    public boolean enabled() {
        return enabled;
    }
}
