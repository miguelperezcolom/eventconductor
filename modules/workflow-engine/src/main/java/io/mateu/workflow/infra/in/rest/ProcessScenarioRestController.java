package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.services.ProcessOperationsService.ProcessNotFoundException;
import io.mateu.workflow.application.usecases.export.ExportProcessScenario;
import io.mateu.workflow.application.usecases.export.ProcessScenarioOptions;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.input.InputLimits;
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
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * {@code GET /workflow/api/processes/{id}/scenario}: the process as a test-kit scenario — what started it, what its
 * tasks, HTTP calls, model calls and agents answered (failures and retries included), the forms completed, the
 * messages received and how far the clock moved, and how it ended — to run with {@code @ScenarioSource} as a
 * regression test (see {@link ExportProcessScenario}). YAML, or JSON for {@code Accept: application/json}.
 *
 * <p>Same access rule as the rest of {@code /workflow/api/**} ({@link EngineApiAccess}) and the process's flow
 * authorization. Sensitive variables are placeholders; {@code includeSensitive=true} (with a {@code reason}) needs a
 * reveal role ({@code workflow.security.sensitive.reveal-roles}) and is audited, as revealing one value is.
 */
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RestController
@RequestMapping("/workflow/api/processes")
@Tag(name = "Processes", description = "Start, read, list and operate processes.")
public class ProcessScenarioRestController {

    static final String YAML = "application/yaml";

    private final ExportProcessScenario export;
    private final MessageApiProperties apiProperties;
    private final ObjectProvider<CallerResolver> callerResolver;

    public ProcessScenarioRestController(ExportProcessScenario export, MessageApiProperties apiProperties,
                                         ObjectProvider<CallerResolver> callerResolver) {
        this.export = export;
        this.apiProperties = apiProperties;
        this.callerResolver = callerResolver;
    }

    @GetMapping(value = "/{id}/scenario", produces = {YAML, MediaType.APPLICATION_JSON_VALUE})
    @Operation(operationId = "exportProcessScenario", summary = "Export a process as a test scenario",
            description = "The process as a scenario of the test kit (workflow-test, @ScenarioSource): its start"
                    + " variables, what each task, HTTP call, model call and agent answered in order (failures and"
                    + " retries included), the forms completed and messages received, the clock moves of its timers,"
                    + " backoffs and timeouts, and how it ended (or where it waits). YAML by default, JSON for"
                    + " Accept: application/json. Sensitive variables are replaced with placeholders of the same shape;"
                    + " includeSensitive=true exports them in clear, needs one of"
                    + " workflow.security.sensitive.reveal-roles and a reason, and is recorded in the process's audit trail.")
    @ApiResponses({@ApiResponse(responseCode = "200", description = "The scenario.", content = {
            @Content(mediaType = YAML, schema = @Schema(type = "string")),
            @Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = @Schema(type = "object"))}),
            @ApiResponse(responseCode = "400", description = "A malformed option, or includeSensitive without a reason.", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "403", description = "The caller may not read the process, or asked for sensitive values without a reveal role.", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "No such process.", content = @Content(mediaType = "application/problem+json", schema = @Schema(implementation = ProblemDetail.class)))})
    public ResponseEntity<String> scenario(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @Parameter(hidden = true) @RequestHeader(value = HttpHeaders.ACCEPT, required = false) String accept,
            @PathVariable("id") String id,
            @Parameter(description = "Sensitive values in clear instead of placeholders: needs a reveal role and a reason; audited")
            @RequestParam(value = "includeSensitive", defaultValue = "false") boolean includeSensitive,
            @Parameter(description = "Why the sensitive values are needed (required with includeSensitive)")
            @RequestParam(value = "reason", required = false) String reason,
            @Parameter(description = "More variables to replace with placeholders: names or globs, comma-separated or repeated (card*,*Token)")
            @RequestParam(value = "mask", required = false) List<String> mask,
            @Parameter(description = "Which final variables expect asserts: none, changed (the default: those the process wrote) or all")
            @RequestParam(value = "expectVariables", required = false) String expectVariables,
            @Parameter(description = "Exactly these final variables in expect, comma-separated or repeated (overrides expectVariables)")
            @RequestParam(value = "variables", required = false) List<String> variables,
            @Parameter(description = "Answer RULE steps with what they returned instead of running the rules in the test")
            @RequestParam(value = "stubRules", defaultValue = "false") boolean stubRules) {
        EngineApiAccess.verify(apiProperties, apiKey);
        InputLimits.checkIdentifier(id, "id");
        var options = new ProcessScenarioOptions(includeSensitive, reason, split(mask),
                ProcessScenarioOptions.ExpectVariables.of(expectVariables), split(variables), stubRules);
        var scenario = export.export(id, options, caller());
        var json = accept != null && accept.contains(MediaType.APPLICATION_JSON_VALUE) && !accept.contains(YAML);
        return ResponseEntity.ok()
                .contentType(json ? MediaType.APPLICATION_JSON : MediaType.parseMediaType(YAML))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline()
                        .filename(json ? scenario.jsonFileName() : scenario.fileName()).build().toString())
                .body(json ? scenario.toJson() : scenario.toYaml());
    }

    private static List<String> split(List<String> values) {
        if (values == null) {
            return List.of();
        }
        return values.stream().flatMap(value -> ProcessScenarioOptions.list(value).stream()).toList();
    }

    private AuthorizationContext caller() {
        var resolver = callerResolver.getIfAvailable();
        return resolver == null ? null : resolver.current();
    }

    @ExceptionHandler(ProcessNotFoundException.class)
    ResponseEntity<ProblemDetail> onNotFound(ProcessNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, e.getMessage());
    }

    @ExceptionHandler(FlowAuthorizationDeniedException.class)
    ResponseEntity<ProblemDetail> onDenied(FlowAuthorizationDeniedException e) {
        return problem(HttpStatus.FORBIDDEN, e.getMessage());
    }

    @ExceptionHandler({InputLimits.InputRejectedException.class, IllegalArgumentException.class})
    ResponseEntity<ProblemDetail> onInvalid(RuntimeException e) {
        return problem(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(ProblemDetail.forStatusAndDetail(status, detail));
    }
}
