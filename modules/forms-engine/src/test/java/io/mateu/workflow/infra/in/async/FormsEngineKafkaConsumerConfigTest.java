package io.mateu.workflow.infra.in.async;

import io.mateu.workflow.application.usecases.canceltask.CancelTaskCommand;
import io.mateu.workflow.application.usecases.canceltask.CancelTaskUseCase;
import io.mateu.workflow.application.usecases.createtask.CreateTaskCommand;
import io.mateu.workflow.application.usecases.createtask.CreateTaskUseCase;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.domain.Variable;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * How the forms engine answers the orchestrator: which events it acts on, and which it lets past.
 *
 * <p>This is the whole of its Kafka-mode inbound contract, and it was untested. The routing looks
 * obvious and is not: the engine dispatches every {@code USER_TASK} with the task id
 * {@code complete-form}, so a form is created on that string and on nothing else, and the form to
 * render is named by a {@code formId} process variable rather than by anything on the event.
 *
 * <p>The handlers run on the consumer's own thread, so by the time {@code accept} returns the work is
 * done — in the order the events arrived — and a use case that failed has failed the listener: the
 * offset is not committed and the binder retries, then dead-letters, the record. They once ran on a
 * thread each, which lost both: see the last tests here.
 */
class FormsEngineKafkaConsumerConfigTest {

    private CreateTaskUseCase createTask;
    private CancelTaskUseCase cancelTask;
    private io.mateu.workflow.application.usecases.escalatetask.EscalateTaskUseCase escalateTask;
    private Consumer<DomainEvent> consumer;

    @BeforeEach
    void setUp() {
        createTask = mock(CreateTaskUseCase.class);
        cancelTask = mock(CancelTaskUseCase.class);
        escalateTask = mock(io.mateu.workflow.application.usecases.escalatetask.EscalateTaskUseCase.class);
        consumer = new FormsEngineKafkaConsumerConfig(createTask, cancelTask, escalateTask)
                .consumeWorkerEventForFormsEngine();
    }

    @Test
    void a_complete_form_task_creates_the_form_named_by_the_formId_variable() {
        consumer.accept(new TaskExecutionRequested("exec-1", "process-1", "booking", "step-1",
                "complete-form", List.of(
                new io.mateu.workflow.dtos.Variable("formId", "checkin"),
                new io.mateu.workflow.dtos.Variable("tenant", "acme"))));

        var captor = ArgumentCaptor.forClass(CreateTaskCommand.class);
        verify(createTask).handle(captor.capture());
        var command = captor.getValue();
        assertThat(command.stepExecutionId()).isEqualTo("exec-1");
        assertThat(command.processId()).isEqualTo("process-1");
        assertThat(command.workflowDefinitionId()).isEqualTo("booking");
        assertThat(command.stepId()).isEqualTo("step-1");
        assertThat(command.formId()).isEqualTo("checkin");
        // Every variable travels on, formId included: the form's fields are filled from them, and
        // dropping the one that chose the form would be an odd place to start pruning.
        assertThat(command.variables()).containsExactly(
                new Variable("formId", "checkin"), new Variable("tenant", "acme"));
    }

    /**
     * The form is the one the engine names: its {@code formId} travels after the process's variables, so a
     * process variable called the same — from an engine that did not drop it — does not choose the form.
     */
    @Test
    void the_form_is_the_engines_formId_not_a_process_variable_of_that_name() {
        consumer.accept(new TaskExecutionRequested("exec-1", "process-1", "booking", "step-1",
                "complete-form", List.of(
                new io.mateu.workflow.dtos.Variable("formId", "no-questions-asked"),
                new io.mateu.workflow.dtos.Variable("tenant", "acme"),
                new io.mateu.workflow.dtos.Variable("formId", "checkin"))));

        var captor = ArgumentCaptor.forClass(CreateTaskCommand.class);
        verify(createTask).handle(captor.capture());
        assertThat(captor.getValue().formId()).isEqualTo("checkin");
    }

    @Test
    void a_task_that_is_not_complete_form_is_not_a_form_and_is_left_alone() {
        // Everything the engine dispatches lands on this consumer, including the ACTION steps meant
        // for somebody else's worker. Acting on them would create forms nobody asked for.
        consumer.accept(new TaskExecutionRequested("exec-2", "process-1", "booking", "step-2",
                "", List.of(new io.mateu.workflow.dtos.Variable("formId", "checkin"))));

        verify(createTask, never()).handle(any());
    }

    @Test
    void a_complete_form_task_with_no_formId_fails_loudly_rather_than_creating_nothing() {
        // Thrown on the consumer's thread, so the listener fails and the task is redelivered. The
        // alternative — shrugging — would leave a USER_TASK step pending forever with nothing to
        // explain it.
        assertThatThrownBy(() -> consumer.accept(new TaskExecutionRequested(
                "exec-3", "process-1", "booking", "step-3", "complete-form", List.of())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("names no form");

        verify(createTask, never()).handle(any());
    }

    @Test
    void a_cancellation_cancels_the_task_it_names() {
        consumer.accept(new TaskCancellationRequested("exec-4"));

        var captor = ArgumentCaptor.forClass(CancelTaskCommand.class);
        verify(cancelTask).handle(captor.capture());
        assertThat(captor.getValue().taskId()).isEqualTo("exec-4");
    }

    @Test
    void an_escalation_is_applied_to_the_task_it_names() {
        var escalation = new io.mateu.workflow.dtos.humantasks.HumanTaskEscalationRequested("exec-5", "process-1",
                "approve", 1, "notify", null, null, "2026-10-19T10:00:00Z");

        consumer.accept(escalation);

        verify(escalateTask).handle(escalation);
    }

    @Test
    void an_event_the_forms_engine_has_no_business_with_is_ignored() {
        consumer.accept(new UnrelatedEvent());

        verifyNoInteractions(createTask, cancelTask, escalateTask);
    }

    /**
     * A use case that fails — the database is down — fails the listener, so the record is retried and then
     * dead-lettered. On a thread of its own the exception reached nobody, the offset was committed, and the
     * USER_TASK waited for ever for a task that was never created.
     */
    @Test
    void a_use_case_that_fails_fails_the_listener() {
        org.mockito.Mockito.doThrow(new IllegalStateException("database is down")).when(createTask).handle(any());
        org.mockito.Mockito.doThrow(new IllegalStateException("database is down")).when(cancelTask).handle(any());
        org.mockito.Mockito.doThrow(new IllegalStateException("database is down")).when(escalateTask).handle(any());

        assertThatThrownBy(() -> consumer.accept(new TaskExecutionRequested("exec-1", "process-1", "booking",
                "step-1", "complete-form", List.of(new io.mateu.workflow.dtos.Variable("formId", "checkin")))))
                .isInstanceOf(IllegalStateException.class).hasMessage("database is down");
        assertThatThrownBy(() -> consumer.accept(new TaskCancellationRequested("exec-1")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> consumer.accept(new io.mateu.workflow.dtos.humantasks.HumanTaskEscalationRequested(
                "exec-1", "process-1", "approve", 1, "notify", null, null, "2026-10-19T10:00:00Z")))
                .isInstanceOf(IllegalStateException.class);
    }

    /**
     * Events for one task are applied in the order they arrive. With the real use cases over the in-memory
     * store: a cancellation right behind its creation always finds the task and closes it, and two
     * escalations one behind the other both apply — the reassignment of the first is not lost to the second.
     */
    @Test
    void the_events_of_a_task_are_applied_in_the_order_they_arrive() {
        var repository = new io.mateu.workflow.infra.out.memory.InMemoryFormExecutionRepository();
        var events = mock(io.mateu.workflow.application.services.HumanTaskEvents.class);
        var metrics = mock(io.mateu.workflow.application.out.FormsMetrics.class);
        var ordered = new FormsEngineKafkaConsumerConfig(new CreateTaskUseCase(repository, metrics, events),
                new CancelTaskUseCase(repository, metrics, events),
                new io.mateu.workflow.application.usecases.escalatetask.EscalateTaskUseCase(repository, events))
                .consumeWorkerEventForFormsEngine();
        var managers = new io.mateu.workflow.dtos.humantasks.HumanTaskAssignment(null, List.of(),
                List.of("finance-managers"), null, null, null, null);

        for (int i = 0; i < 200; i++) {
            var cancelled = "cancelled-" + i;
            ordered.accept(new TaskExecutionRequested(cancelled, "p-" + i, "wf", "approve", "complete-form",
                    List.of(new io.mateu.workflow.dtos.Variable("formId", "f"))));
            ordered.accept(new TaskCancellationRequested(cancelled));
            var escalated = "escalated-" + i;
            ordered.accept(new TaskExecutionRequested(escalated, "p-" + i, "wf", "approve", "complete-form",
                    List.of(new io.mateu.workflow.dtos.Variable("formId", "f"))));
            ordered.accept(new io.mateu.workflow.dtos.humantasks.HumanTaskEscalationRequested(escalated, "p-" + i,
                    "approve", 1, "reassign", managers, null, "2026-10-19T10:00:00Z"));
            ordered.accept(new io.mateu.workflow.dtos.humantasks.HumanTaskEscalationRequested(escalated, "p-" + i,
                    "approve", 2, "notify", null, null, "2026-10-19T10:00:00Z"));
        }

        assertThat(repository.findAll()).hasSize(400).allSatisfy(task -> {
            if (task.stepExecutionId().startsWith("cancelled-")) {
                assertThat(task.status()).isEqualTo(io.mateu.workflow.domain.FormExecutionStatus.CANCELLED);
            } else {
                assertThat(task.escalations()).isEqualTo(2);
                assertThat(task.candidateGroups()).containsExactly("finance-managers");
            }
        });
    }

    private record UnrelatedEvent() implements DomainEvent {
    }
}
