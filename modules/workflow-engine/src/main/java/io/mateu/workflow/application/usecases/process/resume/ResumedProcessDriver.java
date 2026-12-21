package io.mateu.workflow.application.usecases.process.resume;

/**
 * Drives a process that has just been resumed: recomputes its status, lets a step group that failed
 * during the pause recover, starts the rollback a failure during the pause asked for, and steps the
 * flow over. Implemented by the handler that does the same after every step status change.
 */
public interface ResumedProcessDriver {

    void processResumed(String processId);
}
