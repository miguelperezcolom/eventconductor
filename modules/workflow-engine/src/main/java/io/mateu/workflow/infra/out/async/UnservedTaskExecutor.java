package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import lombok.extern.slf4j.Slf4j;

/**
 * The {@link EmbeddedTaskExecutor} in use when the application declares none: it serves nothing, and
 * says so.
 *
 * <p>An embedded engine whose workflows only START, TRANSFORM and END never dispatches a task, so it
 * must not need a worker to start. Before this existed it did: {@link EmbeddedDownstreamEventPublisher}
 * takes an executor in its constructor, and an empty project failed at startup with "required a bean
 * of type EmbeddedTaskExecutor" whatever its workflows contained.
 *
 * <p>A task that reaches it is treated the way the engine treats a task no worker serves in every other
 * mode: it is not failed, it waits. In {@code kafka} mode a task on a topic nobody consumes sits
 * {@code PENDING} until a worker appears or the step's {@code timeout} fires, and the worker SDK, given a
 * task it has no handler for, logs and ignores it unless {@code eventconductor.worker.strict=true}. Here
 * the step stays {@code PENDING} likewise — retries, timeouts and compensation apply as for any slow
 * worker — and the log names the step and says how to provide a worker.
 */
@Slf4j
public class UnservedTaskExecutor implements EmbeddedTaskExecutor {

    @Override
    public void execute(TaskExecutionRequested request) {
        log.warn(message(request));
    }

    /** The warning, also for tests. */
    static String message(TaskExecutionRequested request) {
        var task = request.taskId() != null && !request.taskId().isBlank()
                ? " (task '" + request.taskId() + "')" : "";
        return "No worker serves step '" + request.stepId() + "'" + task + " of workflow '"
                + request.workflowDefinitionId() + "', process " + request.processId()
                + ": the step stays PENDING until a worker reports on it or its timeout fires."
                + " In embedded mode the application runs ACTION steps itself. Provide a worker:"
                + " declare a bean implementing io.mateu.workflow.application.out.EmbeddedTaskExecutor"
                + " (it reports back through UpdateStepExecutionUseCase), or add io.mateu.workflow:worker-embedded"
                + " and write TaskHandlers, or serve the step's topic over HTTP"
                + " (workflow.workers.http.enabled=true, workflow.workers.http.topics).";
    }
}
