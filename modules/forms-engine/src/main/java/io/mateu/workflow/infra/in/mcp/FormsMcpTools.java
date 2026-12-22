package io.mateu.workflow.infra.in.mcp;

import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.usecases.gitimport.ImportFormsFromGitUseCase;
import io.mateu.workflow.mcp.McpSystemContext;
import io.mateu.workflow.mcp.McpTools;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class FormsMcpTools implements McpTools, McpSystemContext {

    @Override
    public String getSystemContext() {
        return """
                Motor de formularios (tareas de usuario):
                - Puedes listar las definiciones de formularios disponibles.
                - Puedes listar y consultar ejecuciones de formularios (tareas pendientes de usuarios).
                - Puedes buscar las tareas que el usuario actual puede ver (searchTasks): las suyas, las que
                  puede reclamar, las de sus grupos, las vencidas; ordenadas por prioridad (0-100) y vencimiento.
                Estados posibles de una ejecución: PENDING, ASSIGNED, COMPLETED, CANCELLED.
                Cada ejecución está asociada a un proceso (processId) y a un paso concreto (stepExecutionId).
                Puede estar asignada a un usuario (userId) u ofrecida a usuarios y grupos candidatos.
                """;
    }


    private final FormRepository formRepository;
    private final FormExecutionRepository formExecutionRepository;
    private final ImportFormsFromGitUseCase importFormsFromGitUseCase;
    private final io.mateu.workflow.application.services.TaskInbox taskInbox;
    private final io.mateu.workflow.application.services.TaskCallers taskCallers;

    public record TaskSummary(
            String id, String formId, String processId, String businessKey, String status, String assignee,
            List<String> candidateUsers, List<String> candidateGroups, int priority, String dueDate,
            boolean overdue, int escalationLevel) {}

    /** The shape before namespaces. */
    public List<TaskSummary> searchTasks(String scope, Boolean overdueOnly, Integer minPriority,
                                         String processId, String businessKey) {
        return searchTasks(scope, overdueOnly, minPriority, processId, businessKey, null);
    }

    @Tool(description = "Search the human tasks (user tasks) the current user may see, most urgent first. "
            + "scope: all (default), mine (assigned to me), candidate (unassigned and offered to me or my groups), "
            + "groups (unassigned and offered to my groups). overdueOnly: only tasks past their due date. "
            + "minPriority: 0-100. processId / businessKey: the tasks of one process. namespace: the tasks of the "
            + "processes in one namespace (\"-\" for none).")
    public List<TaskSummary> searchTasks(String scope, Boolean overdueOnly, Integer minPriority,
                                         String processId, String businessKey,
                                         @org.springframework.ai.tool.annotation.ToolParam(required = false) String namespace) {
        log.info("Searching tasks");
        var query = new io.mateu.workflow.domain.TaskQuery(io.mateu.workflow.domain.TaskQuery.Scope.parse(scope),
                null, minPriority, Boolean.TRUE.equals(overdueOnly) ? Boolean.TRUE : null, null, processId,
                businessKey, null, io.mateu.workflow.domain.TaskQuery.Sort.PRIORITY, 0,
                io.mateu.workflow.domain.TaskQuery.DEFAULT_SIZE).withNamespace(namespace);
        var now = io.mateu.workflow.application.services.TaskInboxOrder.nowUtc();
        return taskInbox.search(query, taskCallers.current()).items().stream()
                .map(task -> new TaskSummary(task.id(), task.formId(), task.processId(), task.businessKey(),
                        task.status().name(), task.userId(), task.candidateUsers(), task.candidateGroups(),
                        task.priorityOrDefault(),
                        task.dueDate() == null ? null : task.dueDate().toInstant(java.time.ZoneOffset.UTC).toString(),
                        task.isOverdue(now), task.escalations()))
                .toList();
    }

    public record FormSummary(String id, String name, String description, int fieldCount) {}

    public record FormExecutionSummary(
            String id, String formId, String processId,
            String stepExecutionId, String status, String userId, String userGroup) {}

    public record FormExecutionDetail(
            String id, String formId, String processId, String stepExecutionId,
            String status, String userId, String userGroup,
            List<String> variables, List<String> values) {}

    @Tool(description = "List all form definitions available in the forms engine")
    public List<FormSummary> listForms() {
        log.info("Listing forms");
        return formRepository.findAll().stream()
                .map(f -> new FormSummary(
                        f.id(), f.name(), f.description(),
                        f.fields() != null ? f.fields().size() : 0))
                .toList();
    }

    @Tool(description = "List the form executions (user tasks, whatever their status) the current user may see, "
            + "with their status and assignment")
    public List<FormExecutionSummary> listFormExecutions() {
        log.info("Listing form executions");
        // The caller's, by the inbox's rule (what the task names, what its form requires) — as searchTasks,
        // the REST API and the pages answer. A task admin sees them all.
        var caller = taskCallers.current();
        return formExecutionRepository.findAll().stream()
                .filter(fe -> taskInbox.sees(fe, caller))
                .map(fe -> new FormExecutionSummary(
                        fe.id(), fe.formId(), fe.processId(),
                        fe.stepExecutionId(), fe.status().name(),
                        fe.userId(), fe.userGroup()))
                .toList();
    }

    @Tool(description = "Import form definitions from configured Git repositories. Scans each repository for JSON files that represent form definitions and upserts them into the system.")
    public String importFormsFromGit() {
        log.info("Importing form definitions from Git repositories");
        var result = importFormsFromGitUseCase.handle();
        var sb = new StringBuilder();
        if (!result.imported().isEmpty()) {
            sb.append("Imported ").append(result.imported().size()).append(" form(s):\n");
            result.imported().forEach(name -> sb.append("  - ").append(name).append("\n"));
        } else {
            sb.append("No new form definitions found.\n");
        }
        if (!result.errors().isEmpty()) {
            sb.append("Errors (").append(result.errors().size()).append("):\n");
            result.errors().forEach(err -> sb.append("  - ").append(err).append("\n"));
        }
        return sb.toString();
    }

    @Tool(description = "Get full details of a form execution the current user may see, including variable values")
    public FormExecutionDetail getFormExecution(String id) {
        log.info("Getting form execution " + id);
        // One the caller may not see is one that does not exist, as the REST API answers 404 for both.
        var caller = taskCallers.current();
        var fe = formExecutionRepository.findById(id)
                .filter(task -> taskInbox.sees(task, caller))
                .orElseThrow(() -> new IllegalArgumentException("FormExecution not found: " + id));
        var vars = fe.variables() != null
                ? fe.variables().stream().map(v -> v.name() + "=" + v.value()).toList()
                : List.<String>of();
        var vals = fe.values() != null
                ? fe.values().stream().map(v -> v.name() + "=" + v.value()).toList()
                : List.<String>of();
        return new FormExecutionDetail(
                fe.id(), fe.formId(), fe.processId(), fe.stepExecutionId(),
                fe.status().name(), fe.userId(), fe.userGroup(), vars, vals);
    }
}
