package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.worker.api.credentials.CredentialAccess;
import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * The internal endpoint a standalone HTTP worker resolves credentials through:
 * {@code POST /workflow/internal/credentials/{name}/access} with {@code X-Service-Key} =
 * {@code workflow.credentials.service-key}. Answers headers-ready material only (see {@link CredentialAccess}).
 * Without a service key configured it does not exist (404). Keep {@code /workflow/internal/**} off the public
 * ingress: it is for workers on the cluster network.
 */
@RestController
public class CredentialAccessController {

    private final CredentialService service;
    private final CredentialsProperties properties;

    public CredentialAccessController(CredentialService service, CredentialsProperties properties) {
        this.service = service;
        this.properties = properties;
    }

    @PostMapping("/workflow/internal/credentials/{name}/access")
    public CredentialAccess access(@RequestHeader(value = "X-Service-Key", required = false) String serviceKey,
                                   @PathVariable("name") String name) {
        var expected = properties.getServiceKey();
        if (expected == null || expected.isBlank()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }
        if (serviceKey == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                serviceKey.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing or invalid X-Service-Key");
        }
        return service.access(name);
    }

    @ExceptionHandler(CredentialUnavailableException.class)
    ProblemDetail onUnavailable(CredentialUnavailableException e) {
        var status = switch (e.reason()) {
            case "UNKNOWN" -> HttpStatus.NOT_FOUND;
            case "STORE_DISABLED" -> HttpStatus.SERVICE_UNAVAILABLE;
            case "UNREACHABLE" -> HttpStatus.BAD_GATEWAY;
            default -> HttpStatus.CONFLICT;
        };
        var problem = ProblemDetail.forStatusAndDetail(status, e.getMessage());
        problem.setProperty("reason", e.reason());
        return problem;
    }
}
