package io.mateu.workflow.application.usecases.completetask;

import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.out.FormsMetrics;
import io.mateu.workflow.application.services.FormSubmission;
import io.mateu.workflow.application.services.TaskAuthorization;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.Value;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.worker.WorkerReply;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

@Service
@Slf4j
@RequiredArgsConstructor
public class CompleteTaskUseCase {

    final FormExecutionRepository formExecutionRepository;
    final FormRepository formRepository;
    final StreamOperations streamBridge;
    final FormsMetrics formsMetrics;
    final TaskAuthorization taskAuthorization;
    final io.mateu.workflow.application.services.HumanTaskEvents humanTaskEvents;
    final io.mateu.workflow.application.services.TaskInbox taskInbox;

    /**
     * Closes a human task and tells the engine — the reply first, and through {@link WorkerReply},
     * so a broker that refuses it is retried and then thrown at the submitter instead of dropped.
     *
     * <p>This is the reply that can least afford to be lost. A form arrives over HTTP, not from a
     * topic, so there is no uncommitted offset to make Kafka redeliver it; and a USER_TASK step is
     * deliberately given no fallback deadline, because people take days. Nothing anywhere would
     * notice: the step waits forever for an answer that was already given.
     *
     * <p>Hence the order. The answers are written on the task, the reply is sent, and only then is the
     * task closed, so both possible failures leave it open and re-submittable: a refused reply takes the
     * answers back off it, and a task that could not be closed after a delivered reply is closed by
     * submitting it again, with the answers it was submitted with (see {@link #begin}). The second reply
     * is harmless: the engine ignores a status update for a step that already reached a terminal state.
     *
     * @throws io.mateu.workflow.application.services.TaskActionRefusedException when the task's form is
     *         not in the catalogue: there is nothing to check the answers, or the person, against
     */
    public void handle(CompleteTaskCommand command) {
        var task = formExecutionRepository.findById(command.taskId()).orElseThrow();
        complete(command, task, task.userId());
    }

    /**
     * Completes the task on behalf of {@code caller}, who must hold it — the rule every page applies,
     * here for the REST API and anything else that acts for a person rather than for the system.
     *
     * @throws io.mateu.workflow.application.services.TaskNotFoundException when they may not see it
     * @throws io.mateu.workflow.application.services.TaskActionRefusedException when they do not hold it
     */
    public void handle(CompleteTaskCommand command, io.mateu.workflow.domain.TaskCaller caller) {
        var task = taskInbox.get(command.taskId(), caller);
        if (!io.mateu.workflow.application.services.TaskVisibility.canComplete(task, caller)) {
            throw new io.mateu.workflow.application.services.TaskActionRefusedException("Task " + command.taskId()
                    + " is completed by whoever holds it" + (task.isAssigned() ? " (" + task.userId() + ")" : "; claim it first"),
                    false);
        }
        complete(command, task, caller == null || caller.subject() == null ? task.userId() : caller.subject());
    }

    /** The {@code actor} a completion names on the engine's step: the person who submitted it. */
    static String actorOf(String subject) {
        return subject == null || subject.isBlank() ? null : "user:" + subject;
    }

    private void complete(CompleteTaskCommand command, FormExecution open, String completedBy) {

        // A task is completed once. Re-submitting one that is already closed used to overwrite the
        // values it was completed with and send the engine a second reply — harmless to the engine,
        // which ignores an update for a step that already finished, but it silently rewrote the
        // record of what the person actually submitted. Same guard, and same reason, as the
        // terminal-status guard on a step execution.
        if (!FormExecutionStatus.PENDING.equals(open.status())
                && !FormExecutionStatus.ASSIGNED.equals(open.status())) {
            log.warn("Task {} is already {} — ignoring a second completion", command.taskId(), open.status());
            return;
        }

        var form = formRepository.findById(open.formId()).orElse(null);
        if (form == null) {
            // The task names a form that is not in the catalogue — never imported, or removed while the
            // task was open. Nothing says what it asks or who may answer it, so it is not completed with
            // no answers and no role check: it waits until the form is back (or an operator completes or
            // cancels the step).
            log.warn("Task {} names form '{}', which is not in the catalogue — not completed", command.taskId(),
                    open.formId());
            throw new io.mateu.workflow.application.services.TaskActionRefusedException("Task " + command.taskId()
                    + " cannot be completed: its form '" + open.formId() + "' is not in the catalogue. Import the"
                    + " form and submit it again.", false);
        }

        // May this person do this work at all. Here rather than only in the page, because completion
        // also arrives from the MCP tool and from anything else that holds this use case — and a
        // check that lives in one of three callers is a check two callers do not make.
        taskAuthorization.refuseIfCallerMayNot("complete", form, command.taskId());

        // What arrived, reduced to what this form declares, and refused outright if a required
        // field is missing. The values are posted by a browser and become process variables that
        // later steps read: without this, which variables a process carries is whoever-submitted's
        // to decide. See FormSubmission.
        var values = cleared(FormSubmission.accepted(form, command.values(), command.taskId()), open);

        var begun = begin(open, values);
        if (begun == null) {
            log.warn("Task {} was closed while it was being completed — its record is left as it is", command.taskId());
            return;
        }

        var execution = open
                .withValues(begun.answers())
                .withStatus(FormExecutionStatus.COMPLETED);

        emitLog(execution);

        try {
            WorkerReply.send(streamBridge, new TaskStatusChanged(
                    execution.stepExecutionId(),
                    TaskStatus.COMPLETED,
                    execution.values().stream().map(v -> new Variable(v.name(), v.value())).toList(),
                    execution.processId(), false,
                    // The dispatch this task was opened for: an answer to a task its step has moved on from is not
                    // taken for the one the step waits for now.
                    execution.attempt()).withActor(actorOf(completedBy)).fromFormsEngine());
        } catch (RuntimeException e) {
            withdraw(execution, begun, e);
            throw e;
        }

        // Written over the task as it is stored now, and only while it is still open: an escalation or a
        // release that came in since it was read is kept (not overwritten with what was read), and a task
        // the engine cancelled meanwhile stays cancelled — its step is over, and the engine ignored the reply.
        var completed = formExecutionRepository.update(execution.id(), current -> current.isOpen()
                ? current.withValues(begun.answers()).withSubmittedAt(null).withUserId(execution.userId()).withStatus(FormExecutionStatus.COMPLETED)
                : null);
        if (completed.isEmpty()) {
            log.warn("Task {} was closed while it was being completed — its record is left as it is", command.taskId());
        } else {
            formsMetrics.taskCompleted(execution.formId(), FormsMetrics.durationOf(execution));
            humanTaskEvents.changed(completed.get(), io.mateu.workflow.dtos.events.integration.HumanTaskChanged.COMPLETED);
        }

        if (!begun.answers().equals(values)) {
            throw new io.mateu.workflow.application.services.TaskActionRefusedException("Task " + command.taskId()
                    + " had already been submitted with other answers, and those are the ones its process has. These"
                    + " were not taken.", false);
        }
    }

    /**
     * Writes the answers on the task, still open, before the engine is told — so that whatever happens next, the
     * task's record and the process have the same ones, and marks them as submitted. A task that has the mark was
     * submitted before: by another request at this very moment, or by one whose node stopped before it closed the
     * task. The engine may have those answers, and it takes the first it is given, so this completion goes on with
     * them. Answers without the mark are a draft — a task admin's, an application's — and the person's replace them.
     *
     * @return what the task is completed with; null when it was closed meanwhile
     */
    private Begun begin(FormExecution open, List<Value> values) {
        // Written by the change, which a store may call more than once: each call says the same of what it was given.
        var stored = new FormExecution[1];
        formExecutionRepository.update(open.id(), current -> {
            stored[0] = current;
            return current.isOpen() && sameHolder(current, open) && current.submittedAt() == null
                    ? current.withValues(values).withSubmittedAt(LocalDateTime.now(ZoneOffset.UTC)) : null;
        });
        var current = stored[0];
        if (current == null || !current.isOpen()) {
            return null;
        }
        if (!sameHolder(current, open)) {
            throw new io.mateu.workflow.application.services.TaskActionRefusedException("Task " + open.id()
                    + " is completed by whoever holds it, and it changed hands while it was being completed", false);
        }
        if (current.submittedAt() == null) {
            return new Begun(values, true, current.values());
        }
        return new Begun(current.values() == null ? List.of() : current.values(), false, null);
    }

    /** The answers a completion goes on with, whether it is the one that wrote them, and what was there before. */
    private record Begun(List<Value> answers, boolean own, List<Value> before) {
    }

    /**
     * The reply was refused: the task goes back to waiting for an answer, which may be another. Not when the answers
     * are of an earlier submission: that one may have reached the engine.
     */
    private void withdraw(FormExecution execution, Begun begun, RuntimeException cause) {
        if (!begun.own()) {
            return;
        }
        try {
            formExecutionRepository.update(execution.id(), current -> current.isOpen()
                    && current.submittedAt() != null && begun.answers().equals(current.values())
                    ? current.withValues(begun.before()).withSubmittedAt(null) : null);
        } catch (RuntimeException e) {
            log.warn("The answers of task {} could not be withdrawn; submitting it again sends the same ones", execution.id(), e);
            cause.addSuppressed(e);
        }
    }

    private static boolean sameHolder(FormExecution one, FormExecution other) {
        return one.isAssigned() ? one.userId().equals(other.userId()) : !other.isAssigned();
    }

    /**
     * The answers, with the fields left without a value said as the process needs it. One that opened with the
     * process's value and comes back with none was emptied, and the process is told so — with an empty text, as when
     * the person empties a text field — or it would keep the old one. Any other field without a value has no answer.
     */
    private static List<Value> cleared(List<Value> values, FormExecution task) {
        var shown = new java.util.HashSet<String>();
        if (task.variables() != null) {
            task.variables().stream()
                    .filter(v -> v != null && v.value() != null && !v.value().isEmpty()
                            // Never shown, so never emptied: see TaskFormValues.
                            && !io.mateu.workflow.crypto.VariableEnvelope.isSealed(v.value()))
                    .forEach(v -> shown.add(v.name()));
        }
        return values.stream()
                .filter(value -> value.value() != null || shown.contains(value.name()))
                .map(value -> value.value() == null ? new Value(value.name(), "") : value)
                .toList();
    }

    /**
     * The log line is a nicety — it annotates the process timeline. Losing it costs a line of
     * history, so it must never be the reason the status reply below does not go out.
     */
    private void emitLog(FormExecution execution) {
        try {
            streamBridge.send("upstream", new TaskLogEmitted(
                    execution.stepExecutionId(),
                    MessageType.Info,
                    "form " + execution.formId() + " completed by " + execution.userId()));
        } catch (RuntimeException e) {
            log.warn("Could not publish the completion log line for task {}; continuing to the status reply",
                    execution.id(), e);
        }
    }

}
