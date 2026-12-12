package io.mateu.workflow.maven;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GenerateConnectorMojoTest {

    static final Path SPEC = Path.of("src/test/resources/openapi/reservations-oauth2.yaml").toAbsolutePath();

    @TempDir
    Path work;

    private GenerateConnectorMojo mojo;

    @BeforeEach
    void setUp() throws Exception {
        mojo = new GenerateConnectorMojo();
        set("spec", SPEC.toString());
        set("connectorVersion", 1);
        set("maxOutputs", 12);
        set("outputDirectory", work.resolve("connectors").toFile());
    }

    private void set(String field, Object value) throws Exception {
        Field f = GenerateConnectorMojo.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(mojo, value);
    }

    @Test
    void writesAConnectorThatValidateAcceptsAndADefinitionCanUse() throws Exception {
        set("id", "acme-reservations");
        set("operations", "createReservation, getReservation");
        mojo.execute();

        var file = work.resolve("connectors/acme-reservations.ecconnector.yaml");
        assertThat(file).exists();
        var connector = new YAMLMapper().readTree(Files.readString(file));
        assertThat(connector.path("operations").properties()).extracting(java.util.Map.Entry::getKey)
                .containsExactly("createReservation", "getReservation");

        // The same checks eventconductor:validate runs: the connector file, then a step that uses it.
        var validator = new SpecValidator();
        assertThat(validator.validate(SpecValidator.Kind.CONNECTOR, connector)).isEmpty();
        validator.addConnector(connector);
        var definition = new ObjectMapper().readTree("""
                {"id": "book-stay", "name": "Book a stay", "version": 1, "steps": [
                  {"id": "start", "type": "START", "name": "Start"},
                  {"id": "book", "type": "HTTP_CALL", "name": "Reserve the room", "preconditionStepId": "start",
                   "http": {"operation": "acme-reservations/createReservation",
                            "auth": {"credential": "acme-reservations"},
                            "input": {"idempotencyKey": "${bookingId}", "propertyId": "${hotelId}",
                                      "guest": {"name": "${guestName}", "email": "${guestEmail}"},
                                      "arrival": "${arrival}", "departure": "${departure}"},
                            "output": {"reservationId": "reservationId", "reservationStatus": "status"}}}
                ]}
                """);
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, definition)).isEmpty();
        var missingInput = new ObjectMapper().readTree(definition.toString().replace("\"arrival\":\"${arrival}\",", ""));
        assertThat(validator.validate(SpecValidator.Kind.WORKFLOW, missingInput)).anyMatch(v -> v.contains("must give input 'arrival'"));
    }

    @Test
    void neverReplacesAnEditedFileUnlessForced() throws Exception {
        mojo.execute();
        var file = work.resolve("connectors/acme-hotels-reservations-api.ecconnector.yaml");
        Files.writeString(file, "# my edits\n");
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoFailureException.class).hasMessageContaining("may hold your edits");
        assertThat(file).hasContent("# my edits");
        set("force", true);
        set("tags", "availability");
        mojo.execute();
        assertThat(Files.readString(file)).contains("listAvailability:").doesNotContain("createReservation:");
    }

    @Test
    void reportsBadOptionsAndDocumentsAsFailures() throws Exception {
        set("connectorVersion", 0);
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoFailureException.class).hasMessageContaining("version");
        set("connectorVersion", 1);
        set("operations", "cancelEverything");
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoFailureException.class)
                .hasMessageContaining("No operation [cancelEverything]");
        set("operations", null);
        set("spec", "http://169.254.169.254/latest/openapi.json");
        set("allowHttp", true);
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoFailureException.class)
                .hasMessageContaining("resolves to an internal address");
    }
}
