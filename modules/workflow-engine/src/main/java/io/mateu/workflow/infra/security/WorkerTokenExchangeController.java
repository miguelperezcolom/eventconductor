package io.mateu.workflow.infra.security;

import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.EngineApiAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Engine-mediated token exchange for workers ({@code TaskContext.tokenFor} with
 * {@code eventconductor.worker.token-exchange.mode=engine}): the worker presents a task's assertion, the engine gets
 * a token on behalf of that task's initiator. Same credentials as the worker API.
 */
@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnBean(WorkerTokenExchange.class)
@Tag(name = "Workers")
public class WorkerTokenExchangeController {

    public record ExchangeRequest(String assertion, String audience, List<String> scopes) {
    }

    public record ExchangeResponse(String accessToken, long expiresIn) {
    }

    private final WorkerTokenExchange exchange;
    private final MessageApiProperties apiProperties;
    private final ObjectProvider<HttpWorkersProperties> workers;

    /** Who is calling, and namespace isolation: absent in hand-built instances (tests), where nobody is judged. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    ObjectProvider<io.mateu.workflow.security.CallerResolver> callerResolver;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    ObjectProvider<io.mateu.workflow.application.services.NamespaceAccess> namespaceAccess;

    public WorkerTokenExchangeController(WorkerTokenExchange exchange, MessageApiProperties apiProperties,
                                         ObjectProvider<HttpWorkersProperties> workers) {
        this.exchange = exchange;
        this.apiProperties = apiProperties;
        this.workers = workers;
    }

    @Operation(operationId = "exchangeWorkerToken", summary = "A token on behalf of a task's initiator",
            description = "Presents a task's assertion and gets an access token for the audience on behalf of the user the task's process runs for (RFC 8693, done by the engine with workflow.security.token-exchange.*). 401 the assertion does not verify; 403 the audience is not in allowed-audiences; 422 NO_INITIATOR the process runs for no user; 502 the identity provider refused.")
    @PostMapping("/workflow/api/workers/token-exchange")
    public ResponseEntity<?> exchange(@io.swagger.v3.oas.annotations.Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                                      @RequestBody(required = false) ExchangeRequest request) {
        io.mateu.workflow.infra.in.rest.WorkerDoor.authorize(workers.getIfAvailable(), apiProperties, apiKey,
                callerResolver, namespaceAccess);
        try {
            if (request == null) throw new WorkerTokenExchange.Refused(400, "BAD_REQUEST", "A body is required: {assertion, audience, scopes}");
            var token = exchange.exchange(request.assertion(), request.audience(), request.scopes());
            return ResponseEntity.ok(new ExchangeResponse(token.accessToken(), token.expiresIn()));
        } catch (WorkerTokenExchange.Refused e) {
            var problem = ProblemDetail.forStatusAndDetail(org.springframework.http.HttpStatusCode.valueOf(e.status()), e.getMessage());
            problem.setProperty("code", e.code());
            return ResponseEntity.status(e.status()).body(problem);
        }
    }
}
