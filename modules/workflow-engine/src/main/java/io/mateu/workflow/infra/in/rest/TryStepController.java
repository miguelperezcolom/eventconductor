package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.trystep.TryStepException;
import io.mateu.workflow.application.trystep.TryStepService;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /workflow/api/try/step}: render or execute one step of a definition the caller sends, against
 * sample variables, outside any process ({@link TryStepService}); {@code POST /workflow/api/try/poll}: the same
 * for a polling trigger's call. Same access rule as the rest of
 * {@code /workflow/api/**} ({@link EngineApiAccess}); on top of it, off unless {@code workflow.try.enabled}
 * (404), a role ({@code workflow.try.required-roles}, 403) and a per-caller rate limit (429).
 */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/workflow/api/try")
@Tag(name = "Try a step", description = "Render or execute one step of a definition being edited, against sample variables.")
public class TryStepController {

    private final TryStepService service;
    private final MessageApiProperties apiProperties;
    private final ObjectProvider<CallerResolver> callerResolver;

    public TryStepController(TryStepService service, MessageApiProperties apiProperties,
                             ObjectProvider<CallerResolver> callerResolver) {
        this.service = service;
        this.apiProperties = apiProperties;
        this.callerResolver = callerResolver;
    }

    @PostMapping("/step")
    @Operation(operationId = "tryStep", summary = "Render or execute one step against sample variables",
            description = "Body: {definition (the .ec.yaml text, or a JSON object), stepId, variables, mode: render|execute}."
                    + " render: what the step would send (HTTP request with credentials redacted, LLM prompt, event,"
                    + " TRANSFORM result, rule inputs), no side effects. execute: HTTP_CALL, LLM_CALL, TRANSFORM and RULE"
                    + " only, synchronously through the same handler a process would use, outside any process (no"
                    + " process, outbox, retry or compensation); answers the response, the variables the step would"
                    + " write and the duration. Requires workflow.try.enabled=true (404 otherwise) and a caller holding"
                    + " workflow.try.required-roles (403); rate-limited per caller (429).")
    public TryStepService.TryStepResult tryStep(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestBody(required = false) TryStepService.TryStepRequest body) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.tryStep(body, caller());
    }

    @PostMapping("/poll")
    @Operation(operationId = "tryPoll", summary = "Render or execute a polling trigger's call",
            description = "Body: {definition (the .ec.yaml text, or a JSON object), triggerId, cursor, mode: render|execute}."
                    + " render: the poll's request (credentials redacted) and how its response is read (items, itemId,"
                    + " cursor). execute: the request made through the HTTP worker's http-poll@1 handler, outside the"
                    + " scheduler; answers the items it would find (id and data), the next cursor and whether the list"
                    + " was cut. Nothing is recorded as seen and no process starts. Same guards as /try/step.")
    public TryStepService.TryStepResult tryPoll(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestBody(required = false) TryStepService.TryPollRequest body) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.tryPoll(body, caller());
    }

    private AuthorizationContext caller() {
        var resolver = callerResolver.getIfAvailable();
        return resolver == null ? null : resolver.current();
    }

    @ExceptionHandler(TryStepException.class)
    ResponseEntity<ProblemDetail> onRefused(TryStepException e) {
        var problem = ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(e.kind().status), e.getMessage());
        problem.setProperty("reason", e.kind().name());
        var response = ResponseEntity.status(e.kind().status);
        if (e.kind() == TryStepException.Kind.RATE_LIMITED) {
            response.header("Retry-After", String.valueOf(Math.max(1, e.retryAfterSeconds())));
        }
        return response.body(problem);
    }

    @ExceptionHandler(InputLimits.InputRejectedException.class)
    ProblemDetail onTooLarge(InputLimits.InputRejectedException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
    }
}
