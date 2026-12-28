package io.mateu.workflow.application.services;

/**
 * The rule could not be had from its source: the catalog is away or does not answer, or what it gave is not a rule.
 * Nothing was evaluated, so the message and the causes carry no fact.
 */
public class RuleUnreadableException extends IllegalStateException {

    private final boolean retryable;

    public RuleUnreadableException(String message, Throwable cause, boolean retryable) {
        super(message, cause);
        this.retryable = retryable;
    }

    /** Whether asking again may give the rule. */
    public boolean retryable() {
        return retryable;
    }
}
