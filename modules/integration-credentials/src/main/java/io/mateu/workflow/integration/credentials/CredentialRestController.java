package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.EngineApiAccess;
import io.mateu.workflow.security.CallerResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * The credential store over REST — {@code /workflow/api/credentials}. Same access rule as the rest of
 * {@code /workflow/api/**} ({@link EngineApiAccess}). Secrets go in (create, rotate) and never come back:
 * every answer is a {@link Credential}, which has none.
 */
@RestController
@RequestMapping("/workflow/api/credentials")
@Tag(name = "Credentials", description = "Credentials HTTP_CALL steps name with auth: { credential: NAME } — stored encrypted, bound to hosts.")
public class CredentialRestController {

    private final CredentialService service;
    private final MessageApiProperties apiProperties;
    private final ObjectProvider<CallerResolver> callerResolver;

    public CredentialRestController(CredentialService service, MessageApiProperties apiProperties,
                                    ObjectProvider<CallerResolver> callerResolver) {
        this.service = service;
        this.apiProperties = apiProperties;
        this.callerResolver = callerResolver;
    }

    /** A credential and the definitions that name it. */
    public record CredentialView(Credential credential, List<String> usedBy) {
    }

    public record RotateRequest(Map<String, String> secrets) {
        @Override
        public String toString() {
            return "RotateRequest[" + (secrets == null ? "" : secrets.keySet()) + "]";
        }
    }

    public record DisableRequest(String reason) {
    }

    @GetMapping
    @Operation(operationId = "listCredentials", summary = "Every credential (never a secret)")
    public List<Credential> list(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.list();
    }

    @GetMapping("/{name}")
    @Operation(operationId = "getCredential", summary = "A credential and the definitions that name it")
    public CredentialView get(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                              @PathVariable("name") String name) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return new CredentialView(service.get(name), service.usedBy(name));
    }

    @GetMapping("/{name}/audit")
    @Operation(operationId = "getCredentialAudit", summary = "Who created, rotated, changed, disabled or deleted it, and refused uses")
    public List<CredentialAuditEntry> audit(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                                            @PathVariable("name") String name,
                                            @RequestParam(value = "limit", defaultValue = "100") int limit) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.audit(name, limit);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "createCredential", summary = "Create a credential",
            description = "type: basic | bearer | api-key | oauth2-client-credentials | oauth2-authorization-code (to import"
                    + " an existing refresh token; a new one is authorised with POST /workflow/api/oauth2/authorizations); hosts: where it may be sent"
                    + " (required); settings: the type's non-secret fields; secrets: the type's secret fields, never"
                    + " returned again.")
    public Credential create(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                             @RequestBody CredentialService.NewCredential request) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.create(request, actor());
    }

    @PatchMapping("/{name}")
    @Operation(operationId = "updateCredential", summary = "Change a credential's description, hosts or settings",
            description = "Null fields are left as they are, and so is the secret - unless hosts or settings.tokenUri change:"
                    + " that sends the secret somewhere else, and it is refused (400) without all of the type's secrets in secrets.")
    public Credential update(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                             @PathVariable("name") String name, @RequestBody CredentialService.CredentialChanges changes) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.update(name, changes, actor());
    }

    @PutMapping("/{name}/secrets")
    @Operation(operationId = "rotateCredential", summary = "Replace a credential's secrets (all of them)")
    public Credential rotate(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                             @PathVariable("name") String name, @RequestBody RotateRequest request) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.rotate(name, request == null ? null : request.secrets(), actor());
    }

    @PostMapping("/{name}/disable")
    @Operation(operationId = "disableCredential", summary = "Switch a credential off: steps that name it fail at once")
    public Credential disable(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                              @PathVariable("name") String name, @RequestBody(required = false) DisableRequest request) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.disable(name, request == null ? null : request.reason(), actor());
    }

    @PostMapping("/{name}/enable")
    @Operation(operationId = "enableCredential", summary = "Switch a credential back on")
    public Credential enable(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                             @PathVariable("name") String name) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.enable(name, actor());
    }

    @DeleteMapping("/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(operationId = "deleteCredential", summary = "Delete a credential no definition names (409 with the list otherwise)")
    public void delete(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                       @PathVariable("name") String name) {
        EngineApiAccess.verify(apiProperties, apiKey);
        service.delete(name, actor());
    }

    private String actor() {
        var resolver = callerResolver.getIfAvailable();
        var caller = resolver == null ? null : resolver.current();
        return caller == null || caller.subject() == null ? "api" : caller.subject();
    }

    @ExceptionHandler(CredentialException.class)
    ProblemDetail onCredentialException(CredentialException e) {
        return ProblemDetail.forStatusAndDetail(CredentialProblems.status(e), e.getMessage());
    }
}
