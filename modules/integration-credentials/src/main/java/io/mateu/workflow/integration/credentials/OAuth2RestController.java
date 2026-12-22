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
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.util.List;

/**
 * OAuth2 authorization code over REST: apps ({@code /workflow/api/oauth2/apps}), starting a consent flow for a new
 * credential ({@code POST /workflow/api/oauth2/authorizations}) or renewing one
 * ({@code POST /workflow/api/credentials/{name}/reauthorize}). Same access rule as the rest of
 * {@code /workflow/api/**}. A client id or secret goes in and never comes back.
 */
@RestController
@RequestMapping("/workflow/api")
@Tag(name = "OAuth2", description = "OAuth2 apps and the consent flow that creates oauth2-authorization-code credentials.")
public class OAuth2RestController {

    private final OAuth2Service service;
    private final MessageApiProperties apiProperties;
    private final ObjectProvider<CallerResolver> callerResolver;

    public OAuth2RestController(OAuth2Service service, MessageApiProperties apiProperties,
                                ObjectProvider<CallerResolver> callerResolver) {
        this.service = service;
        this.apiProperties = apiProperties;
        this.callerResolver = callerResolver;
    }

    /** An app and the credentials granted to it. */
    public record AppView(OAuth2App app, List<String> credentials) {
    }

    public record ReauthorizeRequest(List<String> scopes, List<String> hosts) {
    }

    @GetMapping("/oauth2/apps")
    @Operation(operationId = "listOAuth2Apps", summary = "Every OAuth2 app, from configuration and the store (never a client secret)")
    public List<OAuth2App> listApps(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.listApps();
    }

    @GetMapping("/oauth2/apps/{name}")
    @Operation(operationId = "getOAuth2App", summary = "An OAuth2 app and the credentials granted to it")
    public AppView getApp(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                          @PathVariable("name") String name) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return new AppView(service.getApp(name), service.credentialsOf(name));
    }

    @GetMapping("/oauth2/apps/{name}/audit")
    @Operation(operationId = "getOAuth2AppAudit", summary = "Who created, changed, rotated or deleted an OAuth2 app")
    public List<CredentialAuditEntry> appAudit(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                                               @PathVariable("name") String name,
                                               @RequestParam(value = "limit", defaultValue = "100") int limit) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.appAudit(name, limit);
    }

    @PostMapping("/oauth2/apps")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "createOAuth2App", summary = "Register an OAuth2 app (client)",
            description = "authorizationUri, tokenUri (https), clientId, clientSecret (omit for a public client with"
                    + " PKCE), scopes, pkce (default true), clientAuthentication (basic | post),"
                    + " authorizationParameters, hosts (the API hosts its credentials are bound to by default).")
    public OAuth2App createApp(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                               @RequestBody OAuth2Service.NewApp request) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.createApp(request, actor());
    }

    @PatchMapping("/oauth2/apps/{name}")
    @Operation(operationId = "updateOAuth2App", summary = "Change an OAuth2 app's endpoints, scopes, parameters or hosts",
            description = "Null fields are left as they are, and so is the client secret - unless tokenUri changes: that sends"
                    + " the secret somewhere else, and it is refused (400) without clientSecret, and (409) while credentials are"
                    + " granted to the app.")
    public OAuth2App updateApp(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                               @PathVariable("name") String name, @RequestBody OAuth2Service.AppChanges changes) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.updateApp(name, changes, actor());
    }

    @PutMapping("/oauth2/apps/{name}/client")
    @Operation(operationId = "rotateOAuth2AppClient", summary = "Replace an OAuth2 app's client secret (and id)")
    public OAuth2App rotateClient(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                                  @PathVariable("name") String name, @RequestBody OAuth2Service.ClientRotation rotation) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.rotateClient(name, rotation, actor());
    }

    @DeleteMapping("/oauth2/apps/{name}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(operationId = "deleteOAuth2App", summary = "Delete an OAuth2 app no credential was granted to")
    public void deleteApp(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                          @PathVariable("name") String name) {
        EngineApiAccess.verify(apiProperties, apiKey);
        service.deleteApp(name, actor());
    }

    @PostMapping("/oauth2/authorizations")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(operationId = "startOAuth2Authorization", summary = "Start a consent flow for a new oauth2-authorization-code credential",
            description = "Returns authorizationUrl: open it in a browser, sign in to the provider and consent. The"
                    + " provider redirects to /workflow/oauth2/callback, which stores the credential. Single-use,"
                    + " expires after workflow.credentials.oauth2.authorization-ttl (10 minutes).")
    public OAuth2Service.AuthorizationStart startAuthorization(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestBody OAuth2Service.AuthorizationRequest request) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.startAuthorization(request, actor(), callbackUrl());
    }

    @PostMapping("/credentials/{name}/reauthorize")
    @Operation(operationId = "reauthorizeCredential", summary = "Start a consent flow that renews an oauth2-authorization-code credential",
            description = "After NEEDS_REAUTH, or to change its scopes or its hosts. Returns authorizationUrl, as for a new one.")
    public OAuth2Service.AuthorizationStart reauthorize(
            @Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @PathVariable("name") String name, @RequestBody(required = false) ReauthorizeRequest request) {
        EngineApiAccess.verify(apiProperties, apiKey);
        return service.reauthorize(name, request == null ? null : request.scopes(),
                request == null ? null : request.hosts(), actor(), callbackUrl());
    }

    private static String callbackUrl() {
        return ServletUriComponentsBuilder.fromCurrentContextPath().path(OAuth2Service.CALLBACK_PATH).toUriString();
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
