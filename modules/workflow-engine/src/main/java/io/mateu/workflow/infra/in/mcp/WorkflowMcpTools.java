package io.mateu.workflow.infra.in.mcp;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.application.services.ProcessAnalyticsService;
import io.mateu.workflow.application.usecases.gitimport.ImportWorkflowDefinitionsFromGitUseCase;
import io.mateu.workflow.application.usecases.lifecycle.PauseWorkflowUseCase;
import io.mateu.workflow.application.usecases.lifecycle.ResumeWorkflowUseCase;
import io.mateu.workflow.application.usecases.process.pause.PauseProcessCommand;
import io.mateu.workflow.application.usecases.process.pause.PauseProcessUseCase;
import io.mateu.workflow.application.usecases.process.resume.ResumeProcessCommand;
import io.mateu.workflow.application.usecases.process.resume.ResumeProcessUseCase;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.out.UpstreamEventPublisher;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.mcp.McpSystemContext;
import io.mateu.workflow.mcp.McpTools;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class WorkflowMcpTools implements McpTools, McpSystemContext {

    @Override
    public String getSystemContext() {
        return """
                Motor de orquestación de procesos (Sagas/Workflows):
                - Puedes listar, consultar y diagnosticar procesos de negocio.
                - Puedes consultar variables de proceso, pasos de ejecución y logs.
                - Puedes relanzar un proceso parado (ERROR o CANCELLED) de dos maneras: retryProcess lo retoma donde se quedó (reejecuta solo los pasos fallidos o cancelados) y restartProcess lo repite entero desde el principio (también los pasos que ya habían terminado bien, restaurando las variables iniciales). Los procesos COMPLETED y COMPENSATED son terminales y no admiten ninguna de las dos.
                - Puedes pausar (pauseProcess) y reanudar (resumeProcess) procesos: en pausa no arrancan pasos nuevos y los relojes de timers/timeouts quedan congelados; al reanudar se desplazan por la duración de la pausa.
                - Puedes pausar (pauseWorkflow) y reanudar (resumeWorkflow) una definición completa: pausa todos sus procesos y las instancias nuevas nacen pausadas.
                - Puedes enviar mensajes externos (sendMessage) para reanudar procesos que esperan en un paso MESSAGE, correlacionando por businessKey o por la correlationExpression del paso.
                - Puedes consultar analíticas de procesos por definición (getWorkflowAnalytics): recuentos por estado, tasas de finalización/error, throughput diario y duraciones media/p95 por proceso y por paso.
                - Puedes localizar dónde se atascan los procesos (findBottleneck): paso más lento, pasos con instancias esperando y pasos con fallos.
                - Puedes consultar el consumo de IA (tokens y coste) de un proceso (getProcessAiUsage) o por definición y modelo (getAiUsageSummary).
                Estados posibles de un proceso: PENDING, RUNNING, PAUSED, COMPLETED, CANCELLED, ERROR.
                Cada proceso tiene un ID único, un businessKey (clave de negocio) y un porcentaje de completado.
                Los pasos (StepExecution) contienen el workerId que los ejecutó y su estado individual.
                """;
    }


    private final ProcessRepository processRepository;
    private final StepExecutionRepository stepExecutionRepository;
    private final LogMessageRepository logMessageRepository;
    private final RetryProcessUseCase retryProcessUseCase;
    private final PauseProcessUseCase pauseProcessUseCase;
    private final ResumeProcessUseCase resumeProcessUseCase;
    private final PauseWorkflowUseCase pauseWorkflowUseCase;
    private final ResumeWorkflowUseCase resumeWorkflowUseCase;
    private final ImportWorkflowDefinitionsFromGitUseCase importWorkflowDefinitionsFromGitUseCase;
    private final io.mateu.workflow.application.services.CommandDispatcher commandDispatcher;
    private final io.mateu.workflow.application.services.MessageDispatcher messageDispatcher;
    private final ProcessAnalyticsService processAnalyticsService;
    private final io.mateu.workflow.application.readmodel.ProcessIndexQueryService processIndexQueryService;

    public record ProcessSummary(
            String id, String name, String businessKey,
            String status, int completionPct, String created, String finished) {}

    /**
     * A process. {@code continuedFrom}/{@code continuedAs} link the runs of a CONTINUE_AS_NEW chain (same business
     * key), {@code outcome} is {@code continued} for a run that handed over to the next (2.33).
     */
    public record ProcessDetail(
            String id, String name, String businessKey, String status,
            int completionPct, List<String> variables, List<StepSummary> steps,
            String continuedFrom, String continuedAs, String outcome,
            /* Who the process runs for (type, subject, roles, scopes, allowed claims); null when none was captured. */
            io.mateu.workflow.security.Initiator initiator) {

        public ProcessDetail(String id, String name, String businessKey, String status,
                             int completionPct, List<String> variables, List<StepSummary> steps) {
            this(id, name, businessKey, status, completionPct, variables, steps, null, null, null);
        }

        /** The shape before initiators. */
        public ProcessDetail(String id, String name, String businessKey, String status,
                             int completionPct, List<String> variables, List<StepSummary> steps,
                             String continuedFrom, String continuedAs, String outcome) {
            this(id, name, businessKey, status, completionPct, variables, steps, continuedFrom, continuedAs, outcome,
                    null);
        }
    }

    /**
     * One step execution. A loop runs a step again as a new execution ({@code iteration} 1, 2…, the
     * earlier ones {@code superseded}); a forEach iteration names its container
     * ({@code parentExecutionId}) and its position ({@code itemIndex}).
     */
    /**
     * @param agentInvocationId AGENT steps: the invocation of the published agent; null for every other step
     * @param agentHoldReason   AGENT steps held for review (status REVIEW_REQUIRED): TIMEOUT, CANCELLED or END when
     *                          the engine held it, null when the agent runtime asked for the review
     */
    public record StepSummary(
            String id, String stepId, String status, String workerId, String startedAt,
            int iteration, boolean superseded, String parentExecutionId, Integer itemIndex,
            String agentInvocationId, String agentHoldReason, String itemLabel) {

        /** The shape before forEach labels: an iteration named by its index alone. */
        public StepSummary(String id, String stepId, String status, String workerId, String startedAt,
                           int iteration, boolean superseded, String parentExecutionId, Integer itemIndex,
                           String agentInvocationId, String agentHoldReason) {
            this(id, stepId, status, workerId, startedAt, iteration, superseded, parentExecutionId, itemIndex,
                    agentInvocationId, agentHoldReason, null);
        }

        public StepSummary(String id, String stepId, String status, String workerId, String startedAt) {
            this(id, stepId, status, workerId, startedAt, 0, false, null, null);
        }

        /** The shape before AGENT steps: no invocation. */
        public StepSummary(String id, String stepId, String status, String workerId, String startedAt,
                           int iteration, boolean superseded, String parentExecutionId, Integer itemIndex) {
            this(id, stepId, status, workerId, startedAt, iteration, superseded, parentExecutionId, itemIndex, null, null);
        }
    }

    public record LogEntry(
            String timestamp, String stepExecutionId, String type, String message, String workerId) {}

    /**
     * The listing, for the filtered form of {@link #listProcesses}: field-injected and optional, so the
     * tools keep their constructor (and a deployment without it keeps the unfiltered listing).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessListingService> processListing;

    /** Namespaces: what the caller sees (workflow.security.namespaces.enabled) and the namespace filter. Optional. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.NamespaceAccess> namespaces;

    /** Who is calling, for the namespaces they see; optional. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.security.CallerResolver> callers;

    private io.mateu.workflow.security.AuthorizationContext caller() {
        var resolver = callers == null ? null : callers.getIfAvailable();
        return resolver == null ? null : resolver.current();
    }

    /**
     * The door every tool that reads or commands a process goes through — the one the REST API uses — so that a
     * tool applies the same namespace isolation and flow authorization, for the caller of this MCP session.
     */
    @org.springframework.beans.factory.annotation.Autowired
    io.mateu.workflow.application.services.ProcessOperationsService operations;

    private io.mateu.workflow.application.services.ProcessOperationsService operations() {
        if (operations == null) {
            throw new IllegalStateException("The process operations are not available: no tool can be authorized.");
        }
        return operations;
    }

    /**
     * The process, for a caller who may read it: one in a namespace the caller is not granted is not found (as
     * it is missing from the listings), and one whose definition requires a role the caller lacks is refused.
     */
    private Process readable(String processId) {
        Process process = processRepository.findById(processId)
                .filter(p -> inNamespace(p.getWorkflowDefinitionId(), null))
                .orElseThrow(() -> new IllegalArgumentException("Process not found: " + processId));
        operations().authorizeRead(process, caller());
        return process;
    }

    /** A command asked of {@link #operations}: what it answers, or the refusal as a sentence the agent can relay. */
    private String requested(String what, String processId, java.util.function.BiConsumer<String, io.mateu.workflow.security.AuthorizationContext> command) {
        try {
            command.accept(processId, caller());
        } catch (io.mateu.workflow.application.services.ProcessOperationsService.ProcessNotFoundException
                 | io.mateu.workflow.application.services.ProcessOperationsService.ProcessStateConflictException
                 | io.mateu.workflow.security.FlowAuthorizationDeniedException refused) {
            return "Refused: " + refused.getMessage();
        }
        return what + " requested for process " + processId
                + ". It is carried out by the node that owns the process, so query the process to see the outcome.";
    }

    /** Whether a process of this definition passes the caller's namespaces and the asked-for one. */
    private boolean inNamespace(String definitionId, String namespace) {
        var access = namespaces == null ? null : namespaces.getIfAvailable();
        if (access == null) return true;
        return access.policy().matches(caller(), access.namespaceOf(definitionId), namespace);
    }

    /** The most processes one filtered call returns. */
    static final int MAX_PAGE_SIZE = 500;

    /** Every process, unfiltered — what the tool answered before it took filters. */
    public List<ProcessSummary> listProcesses() {
        return listProcesses(null, null, null, null, null, null, null, null);
    }

    /** The shape before the started-by filter. */
    public List<ProcessSummary> listProcesses(String workflowDefinitionId, String status, String tag, String namespace,
                                              String query, Integer page, Integer size) {
        return listProcesses(workflowDefinitionId, status, tag, namespace, null, query, page, size);
    }

    /** The shape before namespaces. */
    public List<ProcessSummary> listProcesses(String workflowDefinitionId, String status, String tag, String query,
                                              Integer page, Integer size) {
        return listProcesses(workflowDefinitionId, status, tag, null, query, page, size);
    }

    @Tool(description = "List workflow processes with their ID, name, business key, status and completion"
            + " percentage. With no argument it lists every process the caller may see. Optional filters, all ANDed:"
            + " workflowDefinitionId; status (comma-separated: RUNNING,ERROR); tag (processes of the definitions carrying it);"
            + " namespace (the definition's namespace; \"-\" for none); startedBy (the subject that started it, exact); query —"
            + " search-attribute conditions joined by AND, e.g. customerId = \"C-9\" AND amount > 100 (operators ="
            + " > >= < <=; the attributes are the ones the definitions declare in searchAttributes). With a filter the"
            + " answer is one page, newest first: page (0-based) and size (default 100, at most 500).")
    public List<ProcessSummary> listProcesses(
            @org.springframework.ai.tool.annotation.ToolParam(required = false, description = "Only processes of this definition") String workflowDefinitionId,
            @org.springframework.ai.tool.annotation.ToolParam(required = false, description = "Comma-separated statuses") String status,
            @org.springframework.ai.tool.annotation.ToolParam(required = false, description = "Only processes of the definitions carrying this tag") String tag,
            @org.springframework.ai.tool.annotation.ToolParam(required = false, description = "Only processes in this namespace; \"-\" for none") String namespace,
            @org.springframework.ai.tool.annotation.ToolParam(required = false, description = "Only processes started by this subject (exact)") String startedBy,
            @org.springframework.ai.tool.annotation.ToolParam(required = false, description = "Search-attribute conditions: name = value AND name > value") String query,
            @org.springframework.ai.tool.annotation.ToolParam(required = false, description = "0-based page") Integer page,
            @org.springframework.ai.tool.annotation.ToolParam(required = false, description = "Page size, at most 500") Integer size) {
        var listing = processListing == null ? null : processListing.getIfAvailable();
        var filtered = !isBlank(workflowDefinitionId) || !isBlank(status) || !isBlank(tag) || !isBlank(query)
                || !isBlank(namespace) || !isBlank(startedBy);
        if (!filtered || listing == null) {
            log.info("Listing processes");
            return processRepository.findAll().stream()
                    .filter(p -> inNamespace(p.getWorkflowDefinitionId(), namespace))
                    .filter(p -> isBlank(startedBy) || startedBy.trim().equals(p.getInitiatingActor()))
                    .map(p -> new ProcessSummary(
                            p.getId(), p.getName(), p.getBusinessKey(),
                            p.getStatus().name(), p.getCompletionPercentage(),
                            p.getCreated() != null ? p.getCreated().toString() : null,
                            p.getFinished() != null ? p.getFinished().toString() : null))
                    .toList();
        }
        log.info("Listing processes, definition={} status={} tag={} query={}", workflowDefinitionId, status, tag, query);
        InputLimits.checkIdentifier(workflowDefinitionId, "workflowDefinitionId");
        InputLimits.checkIdentifier(tag, "tag");
        InputLimits.checkIdentifier(namespace, "namespace");
        InputLimits.checkIdentifier(startedBy, "startedBy");
        var filter = new io.mateu.workflow.application.out.ProcessListingFilter(null, false,
                isBlank(workflowDefinitionId) ? null : workflowDefinitionId.trim(), statusesOf(status), null, null, null,
                listing.definitionsTagged(isBlank(tag) ? null : tag.trim()),
                io.mateu.workflow.search.SearchQuery.parse(query));
        var access = namespaces == null ? null : namespaces.getIfAvailable();
        if (access != null) {
            var ids = access.narrow(filter.workflowDefinitionIds(), caller(), isBlank(namespace) ? null : namespace.trim());
            filter = new io.mateu.workflow.application.out.ProcessListingFilter(filter.searchText(), false,
                    filter.workflowDefinitionId(), filter.status(), null, null, null, ids, filter.searchAttributes());
        }
        filter = filter.withStartedBy(isBlank(startedBy) ? null : startedBy.trim());
        var pageSize = size == null || size <= 0 ? 100 : Math.min(size, MAX_PAGE_SIZE);
        return listing.search(filter, page == null || page < 0 ? 0 : page, pageSize).content().stream()
                .map(p -> new ProcessSummary(p.id(), p.name(), p.businessKey(), p.status().name(),
                        p.completionPercentage(),
                        p.created() != null ? p.created().toString() : null,
                        p.finished() != null ? p.finished().toString() : null))
                .toList();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Comma-separated statuses; an unknown one is refused with the ones there are. */
    private static java.util.Set<io.mateu.workflow.domain.aggregates.ProcessStatus> statusesOf(String raw) {
        if (isBlank(raw)) {
            return null;
        }
        var statuses = java.util.EnumSet.noneOf(io.mateu.workflow.domain.aggregates.ProcessStatus.class);
        for (var token : raw.split(",")) {
            if (token.isBlank()) {
                continue;
            }
            try {
                statuses.add(io.mateu.workflow.domain.aggregates.ProcessStatus.valueOf(token.trim().toUpperCase(java.util.Locale.ROOT)));
            } catch (IllegalArgumentException unknown) {
                throw new IllegalArgumentException("Unknown status '" + token.trim() + "'; one of "
                        + java.util.Arrays.toString(io.mateu.workflow.domain.aggregates.ProcessStatus.values()));
            }
        }
        return statuses.isEmpty() ? null : statuses;
    }

    @Tool(description = "Get full details of a workflow process including variables and step executions")
    public ProcessDetail getProcessDetails(String processId) {
        log.info("Getting process " + processId);
        Process process = readable(processId);
        var steps = stepExecutionRepository.findByProcess(process).stream()
                .map(s -> new StepSummary(
                        s.getId(), s.getStepId(), s.getStatus().name(),
                        s.getWorkerId(),
                        s.getStartedAt() != null ? s.getStartedAt().toString() : null,
                        s.getIteration(), s.isSuperseded(), s.getParentExecutionId(), s.getItemIndex(),
                        s.getInvocationId(), s.getAgentHoldReason(), s.getItemLabel()))
                .toList();
        // A sensitive variable's value reads as the mask: revealing it is revealProcessVariable, audited.
        var vars = io.mateu.workflow.application.services.SensitiveVariableMasking.variables(process).stream()
                .map(v -> v.name() + "=" + v.value()).toList();
        return new ProcessDetail(
                process.getId(), process.getName(), process.getBusinessKey(),
                process.getStatus().name(), process.getCompletionPercentage(), vars, steps,
                process.getContinuedFromProcessId(), process.getContinuedAsProcessId(), process.outcome(),
                process.getInitiator());
    }

    @Tool(description = "Find a workflow process by its business key — the run that holds the key now (with a"
            + " CONTINUE_AS_NEW chain or a businessKeyPolicy that reuses keys, the latest run; see listRunsOfBusinessKey)")
    public ProcessDetail findProcessByBusinessKey(String businessKey) {
        log.info("Finding process by business key " + businessKey);
        Process process = processRepository.findByBusinessKey(businessKey)
                .filter(p -> inNamespace(p.getWorkflowDefinitionId(), null))
                .orElseThrow(() -> new IllegalArgumentException("No process found for business key: " + businessKey));
        return getProcessDetails(process.getId());
    }

    @Tool(description = "Every run that has had a business key, oldest first: the runs of a CONTINUE_AS_NEW chain"
            + " (linked by continuedFrom/continuedAs) or the runs a businessKeyPolicy let reuse the key.")
    public List<ProcessDetail> listRunsOfBusinessKey(String businessKey) {
        return processRepository.findAllByBusinessKey(businessKey).stream()
                .filter(run -> inNamespace(run.getWorkflowDefinitionId(), null))
                .map(run -> getProcessDetails(run.getId()))
                .toList();
    }

    public record ProcessIndexEntry(
            String processId, String businessKey, String workflowDefinitionId,
            String status, int completionPct, String created, String started, String finished,
            String shardId) {}

    @Tool(description = "List the processes currently in flight (PENDING, RUNNING or PAUSED) from the"
            + " CQRS read model — a single indexed read, so it stays fast at scale and (unlike"
            + " listProcesses) never scans the write tables. Optionally scope to one workflow"
            + " definition by id. Returns empty unless the read model is enabled"
            + " (workflow.projection.enabled); use listProcesses on deployments that keep it off.")
    public List<ProcessIndexEntry> listInFlightProcesses(String workflowDefinitionId) {
        log.info("Listing in-flight processes from the read model, definition=" + workflowDefinitionId);
        var rows = (workflowDefinitionId == null || workflowDefinitionId.isBlank())
                ? processIndexQueryService.findInFlight()
                : processIndexQueryService.findInFlightByDefinition(workflowDefinitionId);
        // As the listing: only the namespaces the caller is granted.
        return rows.stream().filter(row -> inNamespace(row.workflowDefinitionId(), null))
                .map(WorkflowMcpTools::toIndexEntry).toList();
    }

    @Tool(description = "Count processes by status across the whole fleet from the CQRS read model —"
            + " the operator's at-a-glance view (how many RUNNING/PENDING/ERROR/...). Returns empty"
            + " unless the read model is enabled (workflow.projection.enabled).")
    public Map<String, Long> countProcessesByStatus() {
        log.info("Counting processes by status from the read model");
        var access = namespaces == null ? null : namespaces.getIfAvailable();
        if (access == null || access.policy().visibleNamespaces(caller()).isEmpty()) {
            return processIndexQueryService.countByStatus();
        }
        // A caller granted only some namespaces counts only what it may list: the fleet's totals would say how
        // many processes everybody else has.
        var counts = new java.util.TreeMap<String, Long>();
        processIndexQueryService.findByStatuses(List.of(io.mateu.workflow.domain.aggregates.ProcessStatus.values())).stream()
                .filter(row -> inNamespace(row.workflowDefinitionId(), null))
                .forEach(row -> counts.merge(row.status(), 1L, Long::sum));
        return counts;
    }

    private static ProcessIndexEntry toIndexEntry(io.mateu.workflow.application.readmodel.ProcessIndexRow row) {
        return new ProcessIndexEntry(
                row.processId(), row.businessKey(), row.workflowDefinitionId(),
                row.status(), row.completionPercentage(),
                row.created() != null ? row.created().toString() : null,
                row.started() != null ? row.started().toString() : null,
                row.finished() != null ? row.finished().toString() : null,
                row.shardId());
    }

    /** Optional (field-injected, so a hand-built tool object keeps compiling): the AI usage ledger. */
    private io.mateu.workflow.application.aiusage.AiUsageService aiUsageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAiUsageService(io.mateu.workflow.application.aiusage.AiUsageService aiUsageService) {
        this.aiUsageService = aiUsageService;
    }

    @Tool(description = "What a workflow process's steps spent on models (LLM_CALL, AGENT and any worker that"
            + " reports usage): total input/output tokens and cost per currency, the breakdown per model, and one"
            + " record per step attempt and model. Usage that could not be priced counts in the tokens only.")
    public io.mateu.workflow.application.aiusage.AiUsageService.ProcessAiUsage getProcessAiUsage(String processId) {
        readable(processId);
        if (aiUsageService == null) {
            return new io.mateu.workflow.application.aiusage.AiUsageService.ProcessAiUsage(processId,
                    io.mateu.workflow.application.aiusage.AiUsageService.Totals.of(List.of()), List.of(), List.of());
        }
        return aiUsageService.usageOf(processId);
    }

    @Tool(description = "Model tokens and cost per workflow definition and model over the last N days"
            + " (lastDays defaults to 30; 0 for all time). Leave workflowDefinitionId empty for every definition.")
    public List<io.mateu.workflow.application.out.AiUsageRepository.SummaryRow> getAiUsageSummary(
            String workflowDefinitionId, Integer lastDays) {
        if (aiUsageService == null) {
            return List.of();
        }
        int days = lastDays == null ? 30 : lastDays;
        var from = days <= 0 ? null : io.mateu.workflow.time.EngineClock.now().minusDays(days);
        var caller = caller();
        // As GET /ai-usage/summary: without the definitions whose processes the caller may not read.
        return aiUsageService.summary(workflowDefinitionId == null || workflowDefinitionId.isBlank()
                        ? null : workflowDefinitionId, from, null).stream()
                .filter(row -> operations().mayRead(row.workflowDefinitionId(), caller))
                .toList();
    }

    @Tool(description = "Get log messages for a workflow process")
    public List<LogEntry> getProcessLogs(String processId) {
        log.info("Getting logs for process " + processId);
        readable(processId);
        // By process: the log table holds every process's lines, and reading all of it to keep one
        // process's is a full scan per call.
        return logMessageRepository.findByProcessId(processId).stream()
                .map(log -> new LogEntry(
                        log.getTimestamp() != null ? log.getTimestamp().toString() : null,
                        log.getStepExecutionId(), log.getMessageType(),
                        log.getMessage(), log.getWorkerId()))
                .toList();
    }

    @Tool(description = "Pick a stopped workflow process up where it stopped: the steps that failed"
            + " (or, in a CANCELLED process, that were cancelled) run again, while the steps that"
            + " already succeeded are left alone. Works on a process in ERROR or CANCELLED; any"
            + " other status is refused, and so is a process whose saga is rolling back or has rolled"
            + " back: its work is being, or has been, undone. Use this when the failure was the environment — a worker"
            + " that was down, a downstream service that has since recovered.")
    public String retryProcess(String processId) {
        log.info("Retrying process " + processId);
        return requested("Retry", processId, operations()::retry);
    }

    @Tool(description = "Run a stopped workflow process again from the beginning: every step goes"
            + " back to the state it was created in and runs again, including the ones that already"
            + " succeeded, and the process variables are put back to the ones it was created with."
            + " Works on a process in ERROR or CANCELLED; any other status is refused, and so is a process"
            + " whose saga is rolling back or has rolled back. Use this when"
            + " the run itself was wrong rather than its surroundings — and prefer retryProcess when"
            + " re-running successful steps would repeat work that has already had an effect.")
    public String restartProcess(String processId) {
        log.info("Restarting process " + processId + " from the beginning");
        return requested("Restart", processId, operations()::restart);
    }

    @Tool(description = "Pause a PENDING or RUNNING workflow process: no new steps start and timer/timeout clocks freeze until it is resumed. In-flight work is not cancelled — worker reports and messages are still accepted, only successors are held.")
    public String pauseProcess(String processId) {
        log.info("Pausing process " + processId);
        return requested("Pause", processId, operations()::pause);
    }

    @Tool(description = "Resume a PAUSED workflow process: timer/timeout clocks are shifted forward by the pause duration and the flow moves on.")
    public String resumeProcess(String processId) {
        log.info("Resuming process " + processId);
        return requested("Resume", processId, operations()::resume);
    }

    @Tool(description = "Pause a workflow definition: pauses all its PENDING/RUNNING processes, and new instances (cron included) are still created but born PAUSED until the definition is resumed.")
    public String pauseWorkflow(String workflowDefinitionId) {
        log.info("Pausing workflow definition " + workflowDefinitionId);
        try {
            operations().access().authorize(workflowDefinitionId, caller(), "pause workflow '" + workflowDefinitionId + "'");
        } catch (io.mateu.workflow.security.FlowAuthorizationDeniedException refused) {
            return "Refused: " + refused.getMessage();
        }
        pauseWorkflowUseCase.handle(workflowDefinitionId);
        return "Pause triggered for workflow definition " + workflowDefinitionId;
    }

    @Tool(description = "Resume a paused workflow definition: clears the pause flag and resumes all its PAUSED processes (including the ones born paused).")
    public String resumeWorkflow(String workflowDefinitionId) {
        log.info("Resuming workflow definition " + workflowDefinitionId);
        try {
            operations().access().authorize(workflowDefinitionId, caller(), "resume workflow '" + workflowDefinitionId + "'");
        } catch (io.mateu.workflow.security.FlowAuthorizationDeniedException refused) {
            return "Refused: " + refused.getMessage();
        }
        resumeWorkflowUseCase.handle(workflowDefinitionId);
        return "Resume triggered for workflow definition " + workflowDefinitionId;
    }

    @Tool(description = "Send an external message to running workflow processes. Processes waiting on a MESSAGE step with this message name resume when the correlation key matches (the process business key by default, or the value of the step's correlationExpression). The variables map is merged into the process variables. Messages that match no waiting step are ignored, not buffered.")
    public String sendMessage(String messageName, String correlationKey, java.util.Map<String, String> variables) {
        log.info("Sending message " + messageName + " with correlation key " + correlationKey);
        var messageVariables = variables == null ? List.<Variable>of() : variables.entrySet().stream()
                .map(entry -> new Variable(entry.getKey(), entry.getValue()))
                .toList();
        // Checked here as well as at the upstream chokepoint, and for the same reason the REST
        // endpoint does it: under Kafka the dispatch returns before anything has looked at the
        // message, so without this the caller is told it was sent and the refusal happens out of
        // sight. An agent can act on the reason; it cannot act on a dead letter it never sees.
        InputLimits.checkIdentifier(messageName, "messageName");
        InputLimits.checkIdentifier(correlationKey, "correlationKey");
        InputLimits.checkVariables(messageVariables, "message '" + messageName + "'");
        // Under namespace isolation the message goes as its sender: it completes only waits of processes in a
        // namespace the caller is granted (see MessageReceived#sender).
        var access = namespaces == null ? null : namespaces.getIfAvailable();
        messageDispatcher.dispatch(new MessageReceived(messageName, correlationKey, messageVariables)
                .withSender(access == null ? null : access.senderOf(caller())));
        return "Message '" + messageName + "' sent with correlation key '" + correlationKey + "'";
    }

    public record StepStats(
            String stepId, long executions, long completed, long failed, long stuckPendingOrRunning,
            Double avgDurationSeconds, Double p95DurationSeconds, boolean bottleneck) {}

    public record WorkflowAnalytics(
            String workflowDefinitionId, String workflowDefinitionName, int windowDays,
            long totalInstances, Map<String, Long> instancesByStatus,
            double completionRatePct, double errorRatePct, double cancellationRatePct,
            Map<String, Long> processesCreatedPerDay,
            Double avgProcessDurationSeconds, Double p95ProcessDurationSeconds,
            String bottleneckStepId, List<StepStats> steps) {}

    public record BottleneckReport(
            String workflowDefinitionId, String workflowDefinitionName, int windowDays,
            String summary, List<StepStats> steps) {}

    @Tool(description = "Get process analytics for a workflow definition (by id or name): instance counts by status, completion/error/cancellation rates, processes created per day, average and p95 process duration, and per-step durations with the slowest step flagged as bottleneck. lastDays defaults to 30; pass 0 for all time. Leave workflowDefinitionIdOrName empty to get analytics for every definition.")
    public List<WorkflowAnalytics> getWorkflowAnalytics(String workflowDefinitionIdOrName, Integer lastDays) {
        log.info("Getting analytics for " + workflowDefinitionIdOrName + " over last " + lastDays + " days");
        var window = window(lastDays);
        if (workflowDefinitionIdOrName == null || workflowDefinitionIdOrName.isBlank()) {
            return processAnalyticsService.analyzeAll(window, caller()).stream()
                    .map(analytics -> toWorkflowAnalytics(analytics, windowDays(lastDays)))
                    .toList();
        }
        return processAnalyticsService.analyze(workflowDefinitionIdOrName, window, caller())
                .map(analytics -> List.of(toWorkflowAnalytics(analytics, windowDays(lastDays))))
                .orElseThrow(() -> new IllegalArgumentException(
                        "No workflow definition found for: " + workflowDefinitionIdOrName));
    }

    @Tool(description = "Find where processes of a workflow definition (by id or name) get stuck: the slowest step (bottleneck by average duration), steps with instances currently waiting or running, and steps with failures. lastDays defaults to 30; pass 0 for all time.")
    public BottleneckReport findBottleneck(String workflowDefinitionIdOrName, Integer lastDays) {
        log.info("Finding bottleneck for " + workflowDefinitionIdOrName + " over last " + lastDays + " days");
        var analytics = processAnalyticsService.analyze(workflowDefinitionIdOrName, window(lastDays), caller())
                .orElseThrow(() -> new IllegalArgumentException(
                        "No workflow definition found for: " + workflowDefinitionIdOrName));
        var steps = analytics.steps().stream().map(WorkflowMcpTools::toStepStats).toList();
        var summary = new StringBuilder();
        if (analytics.totalInstances() == 0) {
            summary.append("No process instances in the window.");
        } else if (analytics.bottleneckStepId() == null) {
            summary.append("No step has finished executions with measured durations yet.");
        } else {
            var bottleneck = steps.stream().filter(StepStats::bottleneck).findFirst().orElseThrow();
            summary.append("Slowest step (bottleneck): '").append(bottleneck.stepId())
                    .append("' with average ").append(bottleneck.avgDurationSeconds())
                    .append(" s and p95 ").append(bottleneck.p95DurationSeconds()).append(" s.");
        }
        steps.stream().filter(step -> step.stuckPendingOrRunning() > 0).forEach(step ->
                summary.append(" Step '").append(step.stepId()).append("' has ")
                        .append(step.stuckPendingOrRunning()).append(" instance(s) currently waiting or running."));
        steps.stream().filter(step -> step.failed() > 0).forEach(step ->
                summary.append(" Step '").append(step.stepId()).append("' has ")
                        .append(step.failed()).append(" failed execution(s)."));
        return new BottleneckReport(
                analytics.workflowDefinitionId(), analytics.workflowDefinitionName(),
                windowDays(lastDays), summary.toString(), steps);
    }

    private static ProcessAnalyticsService.TimeWindow window(Integer lastDays) {
        var days = windowDays(lastDays);
        return days == 0 ? ProcessAnalyticsService.TimeWindow.all()
                : ProcessAnalyticsService.TimeWindow.lastDays(days);
    }

    private static int windowDays(Integer lastDays) {
        return lastDays == null || lastDays < 0 ? 30 : lastDays;
    }

    private static WorkflowAnalytics toWorkflowAnalytics(ProcessAnalyticsService.DefinitionAnalytics analytics, int windowDays) {
        var byStatus = new java.util.LinkedHashMap<String, Long>();
        analytics.instancesByStatus().forEach((status, count) -> byStatus.put(status.name(), count));
        var perDay = new java.util.LinkedHashMap<String, Long>();
        analytics.createdPerDay().forEach((day, count) -> perDay.put(day.toString(), count));
        return new WorkflowAnalytics(
                analytics.workflowDefinitionId(), analytics.workflowDefinitionName(), windowDays,
                analytics.totalInstances(), byStatus,
                analytics.completionRatePct(), analytics.errorRatePct(), analytics.cancellationRatePct(),
                perDay,
                seconds(analytics.processDuration().average()), seconds(analytics.processDuration().p95()),
                analytics.bottleneckStepId(),
                analytics.steps().stream().map(WorkflowMcpTools::toStepStats).toList());
    }

    private static StepStats toStepStats(ProcessAnalyticsService.StepAnalytics step) {
        return new StepStats(
                step.stepId(), step.executions(), step.completed(), step.failed(), step.active(),
                seconds(step.duration().average()), seconds(step.duration().p95()), step.bottleneck());
    }

    private static Double seconds(java.time.Duration duration) {
        return duration == null ? null : Math.round(duration.toMillis() / 100d) / 10d;
    }

    @Tool(description = "Import workflow definitions from configured Git repositories. Scans each repository for JSON files that represent workflow definitions and upserts them into the system.")
    public String importWorkflowDefinitionsFromGit() {
        log.info("Importing workflow definitions from Git repositories");
        // An import replaces definitions of every namespace: under isolation it is for a caller granted them all.
        var access = namespaces == null ? null : namespaces.getIfAvailable();
        if (access != null && access.policy().visibleNamespaces(caller()).isPresent()) {
            return "Refused: importing definitions changes every namespace; it needs the grant '"
                    + io.mateu.workflow.security.NamespacePolicy.ALL + "'.";
        }
        var result = importWorkflowDefinitionsFromGitUseCase.handle();
        var sb = new StringBuilder();
        if (!result.imported().isEmpty()) {
            sb.append("Imported ").append(result.imported().size()).append(" definition(s):\n");
            result.imported().forEach(name -> sb.append("  - ").append(name).append("\n"));
        } else {
            sb.append("No new workflow definitions found.\n");
        }
        if (!result.errors().isEmpty()) {
            sb.append("Errors (").append(result.errors().size()).append("):\n");
            result.errors().forEach(err -> sb.append("  - ").append(err).append("\n"));
        }
        return sb.toString();
    }
}
