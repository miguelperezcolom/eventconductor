package io.mateu.workflow.worker.api;

import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;

import java.util.List;

/**
 * How the runtime answers the engine, abstracted away from the transport so the same
 * {@link TaskDispatcher} serves both modes. The Kafka adapter implements it over
 * {@code WorkerReply} (Spring Cloud Stream); the embedded adapter over
 * {@code UpdateStepExecutionUseCase} (a direct call). Keeping this interface here — and free of any
 * Spring Cloud Stream type — is what lets {@code worker-api} stay broker-free.
 *
 * <p>An implementation may throw {@link ReplyNotAcceptedException} to signal the reply was refused
 * and the task must be redelivered; every other reason to fail has already become a {@code failed}.
 */
public interface TaskReplySink {

    /** Report the task is running (resets the step's timeout clock). */
    void running(TaskExecutionRequested task);

    /** Report success with the output variables. */
    void completed(TaskExecutionRequested task, List<Variable> variables);

    /** Report failure with a reason. */
    void failed(TaskExecutionRequested task, List<Variable> variables, String reason);

    /**
     * What a handler reported it exchanged ({@link TaskContext#observe}). Only a trial run's sink keeps it;
     * the transports ignore it.
     */
    default void observed(TaskExecutionRequested task, String what, Object value) {
    }

    /**
     * A log line the handler wrote while running ({@link TaskContext#log}), already cut to the limit. Best
     * effort: an implementation must not throw because the engine did not take it (2.50).
     */
    default void logged(TaskExecutionRequested task, MessageType type, String message) {
    }

    /** A resource the handler attached ({@link TaskContext#resource}), already validated. Best effort, as {@link #logged}. */
    default void resourceCreated(TaskExecutionRequested task, String name, String url) {
    }

    /**
     * Variables the handler merged into the process mid-task ({@link TaskContext#variables}), bound and sealed
     * like a completion's. Best effort, as {@link #logged}.
     */
    default void variablesUpdated(TaskExecutionRequested task, List<Variable> variables) {
    }
}
