package io.mateu.workflow.worker.embedded;

import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.application.usecases.stepexecution.update.RegisterLogMessageCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.RegisterLogMessageUseCase;
import io.mateu.workflow.application.usecases.stepexecution.update.RegisterTaskResourceUseCase;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.worker.WorkerReply;
import java.util.List;
import java.util.UUID;

/**
 * Answers the in-process engine by calling {@link UpdateStepExecutionUseCase} directly — the
 * embedded counterpart of the Kafka worker's reply over the {@code upstream} topic. The step is
 * keyed by {@code taskExecutionId} (the engine's step-execution id), the reason rides the command's
 * log so a failure leaves a trace, and the worker-api {@code Variable}s are turned into the domain's. The
 * attempt and, for an AGENT step's {@code run-agent@1}, the invocation id are echoed back, as
 * {@code WorkerReply} does over Kafka: the engine drops an agent reply that does not name its invocation.
 *
 * <p>Wrapped by the runtime's transaction-aware sink, so when the engine runs the task inside a
 * transaction the callback lands in {@code afterCommit}; in memory mode there is no transaction and
 * the call is synchronous and reentrant, exactly as a hand-written embedded worker would be.
 */
final class UpdateStepExecutionSink implements io.mateu.workflow.worker.api.TaskReplySink {

    private final UpdateStepExecutionUseCase updateStepExecution;
    private final RegisterLogMessageUseCase registerLogMessage;
    private final RegisterTaskResourceUseCase registerTaskResource;

    UpdateStepExecutionSink(UpdateStepExecutionUseCase updateStepExecution) {
        this(updateStepExecution, null, null);
    }

    /**
     * @param registerLogMessage   where mid-task log lines go; null drops them
     * @param registerTaskResource where mid-task resources go; null drops them
     */
    UpdateStepExecutionSink(UpdateStepExecutionUseCase updateStepExecution, RegisterLogMessageUseCase registerLogMessage,
                            RegisterTaskResourceUseCase registerTaskResource) {
        this.updateStepExecution = updateStepExecution;
        this.registerLogMessage = registerLogMessage;
        this.registerTaskResource = registerTaskResource;
    }

    @Override
    public void running(TaskExecutionRequested task) {
        updateStepExecution.handle(new UpdateStepExecutionCommand(
                task.taskExecutionId(), List.of(), "", StepExecutionStatus.RUNNING, false, task.attempt(),
                task.invocationId(), false, null));
    }

    @Override
    public void completed(TaskExecutionRequested task, List<io.mateu.workflow.dtos.Variable> variables) {
        updateStepExecution.handle(new UpdateStepExecutionCommand(
                task.taskExecutionId(), toDomain(variables), "", StepExecutionStatus.COMPLETED, false, task.attempt(),
                task.invocationId(), false, null));
    }

    @Override
    public void failed(TaskExecutionRequested task, List<io.mateu.workflow.dtos.Variable> variables,
                       String reason) {
        updateStepExecution.handle(new UpdateStepExecutionCommand(
                task.taskExecutionId(), toDomain(variables), reason == null ? "" : reason,
                StepExecutionStatus.ERROR, false, task.attempt(), task.invocationId(), false, null));
    }

    @Override
    public void logged(TaskExecutionRequested task, MessageType type, String message) {
        if (registerLogMessage != null) {
            registerLogMessage.handle(new RegisterLogMessageCommand(task.taskExecutionId(), type, message));
        }
    }

    @Override
    public void resourceCreated(TaskExecutionRequested task, String name, String url) {
        if (registerTaskResource != null) {
            registerTaskResource.handle(task.taskExecutionId(), UUID.randomUUID().toString(),
                    WorkerReply.RESOURCE_TYPE_LINK, name, url);
        }
    }

    /** A RUNNING update carrying the variables — the engine merges them into the process (2.50). */
    @Override
    public void variablesUpdated(TaskExecutionRequested task, List<io.mateu.workflow.dtos.Variable> variables) {
        updateStepExecution.handle(new UpdateStepExecutionCommand(
                task.taskExecutionId(), toDomain(variables), "", StepExecutionStatus.RUNNING, false, task.attempt(),
                task.invocationId(), false, null));
    }

    private static List<Variable> toDomain(List<io.mateu.workflow.dtos.Variable> variables) {
        return variables.stream().map(v -> new Variable(v.name(), v.value())).toList();
    }
}
