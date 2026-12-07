package io.mateu.workflow.trial;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;

/**
 * Runs one task <em>as a trial</em> — "try a step" ({@code POST /workflow/api/try/step}, mode {@code execute}):
 * synchronously, on the caller's thread, through the same handler a dispatched task reaches, and outside any
 * process. Nothing is replied to the engine, nothing goes to an outbox, nothing is retried or compensated:
 * the outcome comes back to the caller and is gone.
 *
 * <p>Here, in {@code shared}, so that the modules that serve tasks in this JVM can offer them without
 * depending on the engine: {@code worker-api} for every registered {@code TaskHandler} (the built-in
 * {@code http-call@1} and {@code llm-call@1} among them), {@code rule-runtime} for {@code evaluate-rule}. The
 * engine decides <em>which</em> step types may be executed this way; a runner only says whether it serves a
 * task id. A poll trigger's call ({@code http-poll@1}) needs nothing more than its handler being registered.
 */
public interface TaskTrialRunner {

    /** Whether a handler in this JVM serves {@code taskId} ({@code <id>@<version>} or a bare id). */
    boolean serves(String taskId);

    /**
     * Runs the task and answers how it ended. Never throws for the task's own failure — that is a
     * {@link TaskTrialOutcome#failed failed} outcome; only a bug in the runner escapes.
     */
    TaskTrialOutcome run(TaskExecutionRequested task);
}
