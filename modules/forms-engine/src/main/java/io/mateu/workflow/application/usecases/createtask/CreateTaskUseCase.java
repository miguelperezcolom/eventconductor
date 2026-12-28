package io.mateu.workflow.application.usecases.createtask;

import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.FormsMetrics;
import io.mateu.workflow.application.services.HumanTaskEvents;
import io.mateu.workflow.application.services.TaskInboxOrder;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.TaskCaller;
import io.mateu.workflow.domain.Variable;
import io.mateu.workflow.dtos.events.integration.HumanTaskChanged;
import io.mateu.workflow.dtos.humantasks.HumanTaskAssignment;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Opens the task a USER_TASK asks for. Who it is for and how urgent it is arrive already rendered, in
 * the {@code __task} variable (see {@link HumanTaskAssignment}); a task from an engine that sends none
 * names nobody, as every task did before assignment existed. The engine's own variables are not kept
 * among the ones the task shows.
 *
 * <p>A request arrives at least once: a node that stops before it says it is done, or a broker, delivers it again.
 * The step execution and its attempt name one dispatch of the step, so they name its task too: a request that
 * arrives again finds it, whatever became of it, and opens no other. A retry of the step is another attempt.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CreateTaskUseCase {

    final FormExecutionRepository formExecutionRepository;
    final FormsMetrics formsMetrics;
    final HumanTaskEvents humanTaskEvents;

    public void handle(CreateTaskCommand command) {
        if (alreadyOpened(command)) {
            log.info("Attempt {} of step execution {} has its task already: the request arrived again",
                    command.attempt(), command.stepExecutionId());
            return;
        }
        var variables = command.variables() == null ? List.<Variable>of() : command.variables();
        var assignment = assignmentOf(variables);
        var task = FormExecution.builder()
                .id(idOf(command))
                .formId(command.formId())
                .processId(command.processId())
                .stepId(command.stepId())
                .stepExecutionId(command.stepExecutionId())
                .namespace(command.namespace())
                .attempt(command.attempt())
                .status(assignment.assignee() == null ? FormExecutionStatus.PENDING : FormExecutionStatus.ASSIGNED)
                .userId(assignment.assignee())
                .variables(variables.stream()
                        .filter(variable -> !HumanTaskAssignment.isInternalVariable(variable.name()))
                        .toList())
                .values(List.of())
                .candidateUsers(assignment.candidateUsers())
                .candidateGroups(groups(assignment.candidateGroups()))
                .priority(assignment.priorityOrDefault())
                .dueDate(utc(assignment.dueDate()))
                .followUpDate(utc(assignment.followUpDate()))
                .businessKey(assignment.businessKey())
                .createdAt(TaskInboxOrder.nowUtc())
                .escalationLevel(0)
                .restricted(assignment.restricted())
                .build();
        if (!formExecutionRepository.create(task)) {
            log.info("Attempt {} of step execution {} was given its task by another node meanwhile",
                    command.attempt(), command.stepExecutionId());
            return;
        }
        formsMetrics.taskCreated(command.formId());
        humanTaskEvents.changed(task, HumanTaskChanged.CREATED);
        if (task.isAssigned()) {
            humanTaskEvents.changed(task, HumanTaskChanged.ASSIGNED);
        }
    }

    /** Whether the dispatch has its task: also one from an earlier version, whose id says nothing of it. */
    private boolean alreadyOpened(CreateTaskCommand command) {
        return namesItsDispatch(command) && formExecutionRepository.findByStepExecutionId(command.stepExecutionId())
                .stream().anyMatch(task -> command.attempt().equals(task.attempt()));
    }

    /** An engine older than 2.55 does not say which attempt it is: its requests cannot be told from a retry. */
    private static boolean namesItsDispatch(CreateTaskCommand command) {
        return command.stepExecutionId() != null && command.attempt() != null;
    }

    /** The same id for the same dispatch, so that of two nodes given the request at once only one stores the task. */
    static String idOf(CreateTaskCommand command) {
        return (namesItsDispatch(command)
                ? UUID.nameUUIDFromBytes((command.stepExecutionId() + ":" + command.attempt()).getBytes(StandardCharsets.UTF_8))
                : UUID.randomUUID()).toString();
    }

    /**
     * The task's assignment, from its {@code __task} variable; nobody when it has none or it is unreadable.
     * The last one of that name: the engine adds its own after the process's variables, so that one is the
     * engine's whatever the process holds ({@link io.mateu.workflow.dtos.ReservedVariables}).
     */
    static HumanTaskAssignment assignmentOf(List<Variable> variables) {
        return variables.stream()
                .filter(variable -> HumanTaskAssignment.VARIABLE.equals(variable.name()))
                .reduce((first, last) -> last)
                .map(variable -> HumanTaskAssignment.fromJson(variable.value()))
                .orElse(HumanTaskAssignment.none());
    }

    /** Group names as they are compared (see {@link TaskCaller#groupName}). */
    public static List<String> groups(List<String> groups) {
        return groups == null ? List.of() : groups.stream().map(TaskCaller::groupName)
                .filter(group -> !group.isEmpty()).distinct().toList();
    }

    /** An ISO instant as the UTC date-time tasks are stored in; null for none or an unreadable one. */
    public static LocalDateTime utc(String instant) {
        if (instant == null || instant.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.ofInstant(Instant.parse(instant), ZoneOffset.UTC);
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }
}
