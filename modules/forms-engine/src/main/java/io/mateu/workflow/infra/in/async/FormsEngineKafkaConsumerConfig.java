package io.mateu.workflow.infra.in.async;

import io.mateu.workflow.application.usecases.canceltask.CancelTaskCommand;
import io.mateu.workflow.application.usecases.canceltask.CancelTaskUseCase;
import io.mateu.workflow.application.usecases.createtask.CreateTaskCommand;
import io.mateu.workflow.application.usecases.createtask.CreateTaskUseCase;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.domain.Variable;
import io.mateu.workflow.dtos.ReservedVariables;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.function.Consumer;

/**
 * The forms engine's side of a USER_TASK under Kafka: creates the task of a {@code complete-form}
 * request, applies its escalations and cancels it when the engine no longer waits for it.
 *
 * <p>Every event is handled <b>on the consumer thread</b>, as the rules worker does
 * ({@code RuleTaskKafkaConsumerConfig}) and for the same two reasons. Order: the engine emits a task's
 * creation, its escalations and its cancellation one behind the other on the same partition, and they
 * mean what they mean in that order — handed to a thread each, as this once did, a cancellation could run
 * before the creation it cancels and leave the task open for ever. And failure: a use case that throws
 * (the database is down) must fail the listener, so the offset is not committed and the binder retries
 * and then dead-letters the record; on a thread of its own the exception went nowhere, the offset was
 * committed, and the USER_TASK waited for a task that was never created. Creating, escalating or
 * cancelling a task is a row or two: holding the consumer for it costs nothing worth having.
 */
@Configuration
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@RequiredArgsConstructor
@Slf4j
public class FormsEngineKafkaConsumerConfig {

    final CreateTaskUseCase createTaskUseCase;
    final CancelTaskUseCase cancelTaskUseCase;
    final io.mateu.workflow.application.usecases.escalatetask.EscalateTaskUseCase escalateTaskUseCase;

    @Bean
    public Consumer<DomainEvent> consumeWorkerEventForFormsEngine() {
        return event -> {
            // Type and task only: the event may carry variable values (sensitive ones arrive sealed, but a
            // log line is no place for either).
            log.info("Received event: {}", event == null ? null : event.getClass().getSimpleName()
                    + (event instanceof TaskExecutionRequested task ? " " + task.taskExecutionId() : ""));
            // Type patterns, not record patterns: the shared DTOs gain components over time (attempt,
            // priority, invocationId), and a deconstruction would stop compiling at every one.
            if (event instanceof TaskExecutionRequested task && "complete-form".equals(task.taskId())) {
                var variables = task.variables() == null ? List.<io.mateu.workflow.dtos.Variable>of() : task.variables();
                // The engine's formId — the last of that name, never a process variable called the same.
                var formId = ReservedVariables.engineValue(variables, ReservedVariables.FORM_ID);
                if (formId == null || formId.isBlank()) {
                    throw new IllegalArgumentException("Task " + task.taskExecutionId() + " names no form (formId)");
                }
                createTaskUseCase.handle(new CreateTaskCommand(
                        task.taskExecutionId(),
                        task.processId(),
                        task.workflowDefinitionId(),
                        task.stepId(),
                        formId,
                        variables.stream()
                                .map(variable -> new Variable(variable.name(), variable.value()))
                                .toList(),
                        task.namespace(),
                        task.attempt()));
            }
            if (event instanceof io.mateu.workflow.dtos.humantasks.HumanTaskEscalationRequested escalation) {
                escalateTaskUseCase.handle(escalation);
            }
            if (event instanceof TaskCancellationRequested cancellation) {
                cancelTaskUseCase.handle(new CancelTaskCommand(cancellation.taskId()));
            }
        };
    }

}
