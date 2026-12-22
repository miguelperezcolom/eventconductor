package io.mateu.workflow.worker.api;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.security.signing.TokenExchanger;

import java.util.List;

/**
 * Exchanges the task's initiator token (the engine's signed statement of who the process runs for, sent with the
 * task when the engine has {@code workflow.security.initiator-tokens.enabled}) at the identity provider, with this
 * worker's client credentials as the actor.
 */
public final class DirectTaskTokens implements TaskTokens {

    private final TokenExchanger exchanger;

    public DirectTaskTokens(TokenExchanger exchanger) {
        this.exchanger = exchanger;
    }

    @Override
    public String tokenFor(TaskExecutionRequested task, String audience, List<String> scopes) {
        TaskTokens.requireUser(task);
        if (task.initiatorToken() == null || task.initiatorToken().isBlank()) {
            throw new IllegalStateException("Task " + task.taskExecutionId() + " came without an initiator token: set"
                    + " workflow.security.initiator-tokens.enabled=true on the engine, or use"
                    + " eventconductor.worker.token-exchange.mode=engine");
        }
        return exchanger.exchange(task.initiatorToken(), task.initiator().subject(), audience, scopes);
    }
}
