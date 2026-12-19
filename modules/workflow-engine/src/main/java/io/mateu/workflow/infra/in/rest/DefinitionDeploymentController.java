package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.deployment.DefinitionDeploymentService;
import io.mateu.workflow.infra.config.DeploymentProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import io.mateu.workflow.security.FlowAuthorizationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * The definitions deployment API: publish a workflow over HTTP (the IDE plugins' "Deploy to engine", a CI
 * job) instead of from a directory or a git repository.
 *
 * <pre>
 *   PUT    /workflow/api/definitions/{id}   body: the .ec / .ec.yaml / .json text  → 201 new, 200 updated
 *   DELETE /workflow/api/definitions/{id}   archive a definition deployed here       → 200
 * </pre>
 *
 * <p>Off unless {@code workflow.deployment.enabled=true} (404). Who may call it — never anybody by default:
 * <ol>
 *   <li>a <b>deployment API key</b> ({@code workflow.deployment.api-keys.<name>}) in {@code X-Api-Key}; or</li>
 *   <li>a caller the application authenticated — <b>HTTP Basic</b> or an <b>OAuth2 bearer token</b> — holding
 *       every role in {@code workflow.deployment.required-roles} and every scope in
 *       {@code workflow.deployment.required-scopes}; with neither configured, only API keys deploy; or</li>
 *   <li>anybody, with {@code workflow.deployment.allow-unidentified=true} — a local engine on 127.0.0.1 only.</li>
 * </ol>
 * The engine API's own gate ({@link EngineApiAccess}) applies to the second and third, as to every endpoint.
 */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequestMapping("/workflow/api")
@Tag(name = "Definition deployment", description = "Publish and archive workflow definitions over HTTP (opt-in).")
public class DefinitionDeploymentController {

    static final String SHA256_PREFIX = "{sha256}";
    static final String API_KEY_SUBJECT = "api-key:";

    private final DefinitionDeploymentService deployments;
    private final DeploymentProperties properties;
    private final MessageApiProperties access;
    private final ObjectProvider<CallerResolver> callers;

    public DefinitionDeploymentController(DefinitionDeploymentService deployments, DeploymentProperties properties,
                                          MessageApiProperties access, ObjectProvider<CallerResolver> callers) {
        this.deployments = deployments;
        this.properties = properties;
        this.access = access;
        this.callers = callers;
    }

    @PutMapping(value = "/definitions/{id}", consumes = "*/*")
    @Operation(operationId = "deployDefinition", summary = "Deploy a workflow definition",
            description = "Publishes the body — the definition's YAML or JSON, as in a .ec / .ec.yaml file — as definition"
                    + " {id}, through the same validation, connector expansion and versioning as a directory or git import"
                    + " (a new version only when the content changed). 201 when the id is new, 200 otherwise; 400 with"
                    + " the validation problems; 409 when a directory or git source manages the id. Requires"
                    + " workflow.deployment.enabled=true and a deployment API key, or a caller holding"
                    + " workflow.deployment.required-roles / required-scopes.")
    public ResponseEntity<DefinitionDeploymentService.Deployed> deploy(
            @PathVariable("id") String id,
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestBody(required = false) String document) {
        String deployer = authorize(apiKey);
        InputLimits.checkText(document == null ? "" : document, "workflow definition");
        var deployed = deployments.deploy(id, document, deployer, namespaceCaller(apiKey));
        var response = deployed.created()
                ? ResponseEntity.created(URI.create("/workflow/api/definitions/" + deployed.id()))
                : ResponseEntity.ok();
        return response.body(deployed);
    }

    @DeleteMapping("/definitions/{id}")
    @Operation(operationId = "archiveDeployedDefinition", summary = "Archive a deployed workflow definition",
            description = "Archives a definition deployed through this API (deploying it again brings it back). Running"
                    + " processes carry on. 404 when there is no such definition; 409 when it was not deployed here.")
    public DefinitionDeploymentService.Archived archive(
            @PathVariable("id") String id,
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey) {
        return deployments.archive(id, authorize(apiKey), namespaceCaller(apiKey));
    }

    /** Lets the caller in and says who they are, for the audit log; or throws 404, 401 or 403. */
    String authorize(String apiKey) {
        if (!properties.isEnabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "The deployment API is disabled. Set workflow.deployment.enabled=true on the engine.");
        var keyName = matchingKey(properties.getApiKeys(), apiKey);
        if (keyName != null) return API_KEY_SUBJECT + keyName;
        EngineApiAccess.verify(access, apiKey);
        AuthorizationContext caller = caller();
        if (caller == null || caller.subject() == null) {
            if (properties.isAllowUnidentified()) return "unidentified caller (allow-unidentified)";
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Deploying needs credentials: a deployment API key"
                    + " (X-Api-Key), or HTTP Basic / an OAuth2 bearer token that the application authenticates.");
        }
        var roles = clean(properties.getRequiredRoles());
        var scopes = clean(properties.getRequiredScopes());
        if (roles.isEmpty() && scopes.isEmpty()) throw new FlowAuthorizationDeniedException("No role or scope is configured"
                + " for deploying (workflow.deployment.required-roles / required-scopes), so only deployment API keys can deploy.");
        var decision = FlowAuthorizationService.authorize(caller, scopes, roles);
        if (!decision.allowed()) throw FlowAuthorizationDeniedException.of("deploy workflow definitions", caller.subject(),
                decision.missingScopes(), decision.missingRoles());
        return caller.subject();
    }

    /**
     * Who the deployment is judged as under namespace isolation, once {@link #authorize} let it in: the caller
     * with its grants; the engine for a deployment API key or an allowed unidentified caller, which are not
     * somebody with grants — whoever holds a deployment key deploys to every namespace.
     */
    AuthorizationContext namespaceCaller(String apiKey) {
        if (matchingKey(properties.getApiKeys(), apiKey) != null) return AuthorizationContext.SYSTEM;
        var caller = caller();
        return caller == null || caller.subject() == null ? AuthorizationContext.SYSTEM : caller;
    }

    /** The name of the deployment key {@code received} matches, compared in constant time, or null. */
    static String matchingKey(Map<String, String> keys, String received) {
        if (received == null || received.isBlank() || keys == null || keys.isEmpty()) return null;
        byte[] raw = received.getBytes(StandardCharsets.UTF_8);
        byte[] hashed = sha256Hex(received).getBytes(StandardCharsets.UTF_8);
        String found = null;
        for (var entry : keys.entrySet()) {
            var expected = entry.getValue();
            if (expected == null || expected.isBlank()) continue;
            boolean match = expected.startsWith(SHA256_PREFIX)
                    ? MessageDigest.isEqual(expected.substring(SHA256_PREFIX.length()).trim().toLowerCase()
                            .getBytes(StandardCharsets.UTF_8), hashed)
                    : MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), raw);
            // Every key is compared, so the time taken does not say which one matched.
            if (match && found == null) found = entry.getKey();
        }
        return found;
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> clean(List<String> values) {
        return values == null ? List.of()
                : values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).toList();
    }

    private AuthorizationContext caller() {
        var resolver = callers.getIfAvailable();
        return resolver == null ? null : resolver.current();
    }

    @ExceptionHandler(DefinitionDeploymentService.Conflict.class)
    ProblemDetail conflict(RuntimeException error) { return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, error.getMessage()); }
    @ExceptionHandler(DefinitionDeploymentService.NotFound.class)
    ProblemDetail missing(RuntimeException error) { return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, error.getMessage()); }
    @ExceptionHandler(FlowAuthorizationDeniedException.class)
    ProblemDetail denied(RuntimeException error) { return ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN, error.getMessage()); }
    @ExceptionHandler(ResponseStatusException.class)
    ProblemDetail status(ResponseStatusException error) { return ProblemDetail.forStatusAndDetail(error.getStatusCode(), error.getReason()); }

    /** 400, with each problem of a validation message on its own in {@code problems}, for the IDE to list. */
    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class, InputLimits.InputRejectedException.class,
            io.mateu.workflow.application.services.WorkflowDefinitionValidator.WorkflowDefinitionValidationException.class})
    ProblemDetail invalid(Exception error) {
        var message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        var detail = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, message);
        var lines = Arrays.stream(message.split("\n")).map(String::strip).filter(l -> !l.isEmpty()).toList();
        detail.setProperty("problems", lines.size() > 1 && lines.get(0).endsWith(":") ? lines.subList(1, lines.size()) : lines);
        return detail;
    }
}
