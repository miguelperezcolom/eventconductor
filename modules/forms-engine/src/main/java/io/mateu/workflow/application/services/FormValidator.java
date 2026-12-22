package io.mateu.workflow.application.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import io.mateu.workflow.analysis.DefinitionSchemas;
import io.mateu.workflow.domain.Form;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.stream.Collectors;

/**
 * Validates a {@link Form} against the JSON schema defined in {@code form-schema.json}.
 *
 * <p>Throws {@link FormValidationException} if any violation is found.
 *
 * <p>Every {@code FormRepository} runs it in {@code save} — the one place an import, the editor and the
 * catalogue page all go through — so what the schema refuses (an image with a {@code javascript:} url, a
 * component with an {@code on…} attribute, two fields with one id) is refused whatever the persistence.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FormValidator {

    private static final String SCHEMA_RESOURCE = "form-schema.json";

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private volatile Schema schema;

    @PostConstruct
    void init() throws IOException {
        schema();
    }

    /** Loaded on first use too, so a repository built outside Spring (a test, the runner) validates as well. */
    private Schema schema() throws IOException {
        var loaded = schema;
        if (loaded == null) {
            try (var stream = new ClassPathResource(SCHEMA_RESOURCE).getInputStream()) {
                loaded = DefinitionSchemas.registry().getSchema(stream);
                schema = loaded;
                log.debug("Loaded form JSON schema from classpath:{}", SCHEMA_RESOURCE);
            }
        }
        return loaded;
    }

    public void validate(Form form) {
        // What the schema cannot express — field ids that must differ from one another. Checked
        // first, so a form with two fields called the same thing is refused by name rather than
        // passing and then behaving arbitrarily at submission time.
        form.checkInvariants();
        try {
            var violations = schema().validate(definition(form), InputFormat.JSON);
            if (!violations.isEmpty()) {
                String details = violations.stream()
                        .map(v -> v.getInstanceLocation() + ": " + v.getMessage())
                        .collect(Collectors.joining("\n"));
                throw new FormValidationException(
                        "Form '" + form.name() + "' is invalid:\n" + details);
            }
        } catch (FormValidationException e) {
            throw e;
        } catch (Exception e) {
            throw new FormValidationException(
                    "Could not validate form: " + e.getMessage(), e);
        }
    }

    /** The form as its file has it: its drawing is another file, checked when it was read. */
    private String definition(Form form) throws IOException {
        var tree = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.valueToTree(form);
        tree.remove("layout");
        return objectMapper.writeValueAsString(tree);
    }

    public static class FormValidationException extends RuntimeException {
        public FormValidationException(String message) {
            super(message);
        }
        public FormValidationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
