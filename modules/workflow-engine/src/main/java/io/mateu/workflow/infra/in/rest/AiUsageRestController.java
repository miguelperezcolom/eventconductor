package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.aiusage.AiUsageService;
import io.mateu.workflow.application.out.AiUsageRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.ProcessOperationsService.ProcessNotFoundException;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Token and cost accounting of AI work over REST: what a process's steps spent on models, and totals per
 * definition and model over a period. Same access rule as the rest of {@code /workflow/api/**}
 * ({@link EngineApiAccess}); with flow authorization, a process is readable as for {@code GET /processes/{id}}
 * and the summary leaves out the definitions the caller may not read.
 */
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RestController
@Tag(name = "AI usage", description = "Tokens and cost of LLM_CALL, AGENT and any step whose worker reports model usage.")
public class AiUsageRestController {

    private final AiUsageService usage;
    private final ProcessOperationsService processes;
    private final MessageApiProperties apiProperties;
    private final ObjectProvider<CallerResolver> callerResolver;

    public AiUsageRestController(AiUsageService usage, ProcessOperationsService processes,
                                 MessageApiProperties apiProperties, ObjectProvider<CallerResolver> callerResolver) {
        this.usage = usage;
        this.processes = processes;
        this.apiProperties = apiProperties;
        this.callerResolver = callerResolver;
    }

    @GetMapping("/workflow/api/processes/{id}/ai-usage")
    @Operation(operationId = "getProcessAiUsage", summary = "What the process's steps spent on models",
            description = "Totals, the breakdown per model and every record (one per step attempt and model)."
                    + " Costs are per currency; usage that could not be priced counts in the tokens only.")
    @ApiResponses({@ApiResponse(responseCode = "200", description = "The process's AI usage (empty when it used none)."),
            @ApiResponse(responseCode = "403", description = "The caller may not read the process.", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "No such process.", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))})
    public AiUsageService.ProcessAiUsage process(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @PathVariable("id") String id) {
        EngineApiAccess.verify(apiProperties, apiKey);
        processes.get(id, caller());
        return usage.usageOf(id);
    }

    @GetMapping("/workflow/api/ai-usage/summary")
    @Operation(operationId = "getAiUsageSummary", summary = "Tokens and cost per definition and model",
            description = "Of the usage recorded in [from, to) — both optional, ISO local date-times — for one"
                    + " definition or all of them.")
    @ApiResponses({@ApiResponse(responseCode = "200", description = "One row per definition, model and currency.")})
    public List<AiUsageRepository.SummaryRow> summary(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestParam(value = "workflowDefinitionId", required = false) String workflowDefinitionId,
            @RequestParam(value = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(value = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to) {
        EngineApiAccess.verify(apiProperties, apiKey);
        var caller = caller();
        var definition = workflowDefinitionId == null || workflowDefinitionId.isBlank() ? null : workflowDefinitionId;
        return usage.summary(definition, from, to).stream()
                .filter(row -> processes.mayRead(row.workflowDefinitionId(), caller))
                .toList();
    }

    private AuthorizationContext caller() {
        var resolver = callerResolver.getIfAvailable();
        return resolver == null ? null : resolver.current();
    }

    @ExceptionHandler(ProcessNotFoundException.class)
    ProblemDetail onNotFound(ProcessNotFoundException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(FlowAuthorizationDeniedException.class)
    ProblemDetail onDenied(FlowAuthorizationDeniedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, e.getMessage());
    }
}
