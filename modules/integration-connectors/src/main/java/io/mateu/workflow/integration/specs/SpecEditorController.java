package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.databind.JsonNode;
import io.mateu.workflow.security.console.ConsoleAccess;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * An OpenAPI or AsyncAPI document as the workflow editor reads it, to list its operations and their fields:
 * {@code GET /api/workflow-specs?location=specs/rumbo.yaml}, resolved like an import does without a file
 * ({@code workflow.specs.directories}, {@code classpath:specs/}, an https URL). Under the console's access rule,
 * like the connector catalogue; the document is returned as JSON.
 */
@RestController
public class SpecEditorController {

    private final SpecResolver specs;
    private final ObjectProvider<ConsoleAccess> access;
    private final Environment environment;

    public SpecEditorController(SpecResolver specs, ObjectProvider<ConsoleAccess> access, Environment environment) {
        this.specs = specs;
        this.access = access;
        this.environment = environment;
    }

    @GetMapping("/api/workflow-specs")
    public JsonNode document(@RequestParam String location) {
        var guard = access.getIfAvailable();
        boolean allowed = guard != null ? guard.allows()
                : environment.getProperty(ConsoleAccess.ALLOW_ANONYMOUS, Boolean.class, false);
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, ConsoleAccess.REFUSED);
        }
        try {
            return specs.resolve(location, "spec", "The editor").document();
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        }
    }
}
