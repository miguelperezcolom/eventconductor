package io.mateu.workflow.application.services;

import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The answer an embedded worker gave and the store could not take. All that comes out of the worker is an exception,
 * which reads as the worker's failure; its work is done, though, and this is what it said about it.
 *
 * <p>Whoever runs a worker opens one around the run, on the thread the worker answers on.
 */
public final class UnstoredAnswer implements AutoCloseable {

    private static final ThreadLocal<UnstoredAnswer> CURRENT = new ThreadLocal<>();

    private final UnstoredAnswer outer = CURRENT.get();
    private final String stepExecutionId;
    private UpdateStepExecutionCommand answer;
    private boolean storeAway;

    private UnstoredAnswer(String stepExecutionId) {
        this.stepExecutionId = stepExecutionId;
        CURRENT.set(this);
    }

    public static UnstoredAnswer whileRunning(String stepExecutionId) {
        return new UnstoredAnswer(stepExecutionId);
    }

    /** The store took {@code command}: nothing is owed for its step. */
    public static void stored(UpdateStepExecutionCommand command) {
        record(command, null);
    }

    /** The store could not take {@code command} for now. */
    public static void notStored(UpdateStepExecutionCommand command) {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            return; // the worker answered inside a transaction of its own that writes nothing: no later time helps
        }
        if (CURRENT.get() != null) {
            CURRENT.get().storeAway = true;
        }
        if (command.status() == StepExecutionStatus.COMPLETED || command.status() == StepExecutionStatus.ERROR
                || command.status() == StepExecutionStatus.TIMEOUT) {
            record(command, command);
        }
    }

    private static void record(UpdateStepExecutionCommand command, UpdateStepExecutionCommand answer) {
        var current = CURRENT.get();
        if (current != null && current.stepExecutionId.equals(command.stepId())) {
            current.answer = answer;
        }
    }

    /** Whether {@code failure}, which came out of the worker, is one that time may cure. */
    public boolean isRetryable(Throwable failure) {
        return storeAway ? EventFailures.isRetryable(failure) : EventFailures.isRetryableForAWorker(failure);
    }

    /** What the worker answered and is not stored; null when there is nothing. */
    public UpdateStepExecutionCommand get() {
        return answer;
    }

    @Override
    public void close() {
        if (outer == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(outer);
        }
    }
}
