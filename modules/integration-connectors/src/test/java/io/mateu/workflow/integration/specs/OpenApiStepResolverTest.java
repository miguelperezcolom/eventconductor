package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.ImportContext;
import io.mateu.workflow.domain.aggregates.HttpCall;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenApiStepResolverTest {

    static final YAMLMapper YAML = new YAMLMapper();

    @TempDir
    Path root;

    OpenApiStepResolver resolver = new OpenApiStepResolver(new SpecResolver(new SpecsProperties(),
            OpenApiStepResolverTest.class.getClassLoader()));

    static String spec() {
        try (var in = OpenApiStepResolverTest.class.getClassLoader().getResourceAsStream("specs/reservas.yaml")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static WorkflowDefinition definition(String httpBlock) throws IOException {
        return YAML.readValue("""
                id: reservar
                name: Reservar
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: crear
                    type: HTTP_CALL
                    name: Crear la reserva
                    preconditionStepId: start
                    http:
                """ + httpBlock.strip().indent(6), WorkflowDefinition.class);
    }

    HttpCall expanded(String httpBlock) throws IOException {
        return resolver.expand(definition(httpBlock)).steps().get(1).http();
    }

    static final String CALL = """
            openapi: reservas.yaml
            operationId: crearReserva
            input:
              hotel: "${hotel}"
              guest: "${guest}"
              nights: "${nights}"
            output:
              localizador: body.locator
              habitacion: body.room.number
            """;

    @Test
    void expandsTheOperationFromTheClasspathIntoThePlainRequest() throws IOException {
        var http = expanded(CALL);
        assertThat(http.method()).isEqualTo("POST");
        assertThat(http.url()).isEqualTo("https://reservas.example.com/api/hotels/${hotel}/bookings");
        assertThat(http.body()).isEqualTo(Map.of("guest", "${guest}", "nights", "${nights}"));
        assertThat(http.input()).containsEntry("hotel", "${hotel}");
        assertThat(http.output()).containsEntry("localizador", "body.locator").containsEntry("habitacion", "body.room.number");
        assertThat(http.openapi()).isEqualTo("reservas.yaml");
        assertThat(http.operationId()).isEqualTo("crearReserva");
        assertThat(http.openapiSha256()).hasSize(64);
        assertThat(http.operation()).isNull();
        assertThat(http.operationTitle()).isEqualTo("Reservas · Create a booking");
    }

    @Test
    void resolvesRelativeToTheDefinitionsFileAndIsDeterministic() throws IOException {
        Files.createDirectories(root.resolve("flows/specs"));
        Files.writeString(root.resolve("flows/specs/api.yaml"), spec());
        var definition = definition(CALL.replace("openapi: reservas.yaml", "openapi: specs/api.yaml"));
        var context = new ImportContext(root, root.resolve("flows"), null);
        var first = ImportContext.with(context, () -> resolver.expand(definition)).steps().get(1).http();
        var second = ImportContext.with(context, () -> resolver.expand(definition)).steps().get(1).http();
        assertThat(first).isEqualTo(second);
        // Reformatting the YAML does not change the hash; changing the content does.
        Files.writeString(root.resolve("flows/specs/api.yaml"), "# a comment\n" + spec());
        var reformatted = ImportContext.with(context, () -> resolver.expand(definition)).steps().get(1).http();
        assertThat(reformatted.openapiSha256()).isEqualTo(first.openapiSha256());
        Files.writeString(root.resolve("flows/specs/api.yaml"), spec().replace("Create a booking", "Book"));
        var changed = ImportContext.with(context, () -> resolver.expand(definition)).steps().get(1).http();
        assertThat(changed.openapiSha256()).isNotEqualTo(first.openapiSha256());
    }

    @Test
    void neverReadsOutsideTheSourcesRoot() throws IOException {
        Files.createDirectories(root.resolve("repo"));
        Files.writeString(root.resolve("secret.yaml"), spec());
        var definition = definition(CALL.replace("openapi: reservas.yaml", "openapi: ../secret.yaml"));
        assertThatThrownBy(() -> ImportContext.with(new ImportContext(root.resolve("repo"), root.resolve("repo"), null),
                () -> resolver.expand(definition)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("must be a relative path");
    }

    @Test
    void usesTheDocumentsAnIdeTestRunAttaches() throws IOException {
        var definition = definition(CALL.replace("openapi: reservas.yaml", "openapi: specs/remote.yaml"));
        var http = ImportContext.with(ImportContext.attached(Map.of("specs/remote.yaml", spec())),
                () -> resolver.expand(definition)).steps().get(1).http();
        assertThat(http.method()).isEqualTo("POST");
    }

    @Test
    void aConnectionGivesTheBaseUrlInsteadOfTheDocumentsServer() throws IOException {
        var http = expanded(CALL + "connection: reservas\n");
        assertThat(http.connection()).isEqualTo("reservas");
        assertThat(http.url()).isNull();
        assertThat(http.path()).isEqualTo("/hotels/${hotel}/bookings");
    }

    @Test
    void refusesAnUnknownOperationAMissingRequiredInputAndAnUnknownInput() throws IOException {
        assertThatThrownBy(() -> expanded(CALL.replace("operationId: crearReserva", "operationId: borrarReserva")))
                .hasMessageContaining("borrarReserva");
        assertThatThrownBy(() -> expanded(CALL.replace("  guest: \"${guest}\"\n", "")))
                .hasMessageContaining("must give input 'guest'")
                .hasMessageContaining("OpenAPI operation 'crearReserva'");
        assertThatThrownBy(() -> expanded(CALL.replace("  nights:", "  noches: 1\n  nights:")))
                .hasMessageContaining("gives input 'noches'");
    }

    @Test
    void refusesAnOutputThatReadsWhatTheResponseDoesNotDeclare() throws IOException {
        assertThatThrownBy(() -> expanded(CALL.replace("body.room.number", "body.room.floor")))
                .hasMessageContaining("reads body.room.floor")
                .hasMessageContaining("[number]");
    }

    @Test
    void refusesRequestFieldsBesideTheOperationAndAMissingOperationId() throws IOException {
        assertThatThrownBy(() -> expanded(CALL + "method: GET\n")).hasMessageContaining("defines method");
        assertThatThrownBy(() -> expanded("openapi: reservas.yaml\n")).hasMessageContaining("needs the operationId");
    }

    @Test
    void aMissingDocumentNamesWhereItLooked() throws IOException {
        assertThatThrownBy(() -> expanded(CALL.replace("reservas.yaml", "nope.yaml")))
                .hasMessageContaining("'nope.yaml' not found").hasMessageContaining("classpath:specs/");
    }

    @Test
    void aStepWithoutOpenapiSerializesAsBefore() throws Exception {
        var plain = new HttpCall(null, "GET", "https://x", null, null, null, null, null, null, null, null, null);
        assertThat(io.mateu.core.infra.JsonSerializer.toJson(plain)).doesNotContain("openapi").doesNotContain("operationId");
        assertThat(List.of(plain)).hasSize(1);
    }
}
