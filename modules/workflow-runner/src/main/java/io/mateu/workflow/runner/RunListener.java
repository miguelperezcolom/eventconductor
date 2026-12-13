package io.mateu.workflow.runner;

import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * What happens during a run, as it happens — on the engine's thread, inside the call that made it happen. The
 * console prints it; a debugger stops on it.
 */
interface RunListener {

    /**
     * A step execution was stored with a status it did not have before — a new one, or a transition.
     *
     * @param previous its status before, or null when it is new
     * @param elapsed  wall-clock time since it was first stored (zero for a new one)
     */
    default void stepChanged(StepExecution execution, StepExecutionStatus previous, Duration elapsed) {
    }

    /** The engine logged something about a process. */
    default void logged(LogMessage message) {
    }

    /** The run moved the engine clock to {@code to}, where something was due. */
    default void clockMoved(LocalDateTime from, LocalDateTime to) {
    }
}
