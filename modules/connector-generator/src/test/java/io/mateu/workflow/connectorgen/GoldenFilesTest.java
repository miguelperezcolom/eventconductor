package io.mateu.workflow.connectorgen;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.InputFormat;
import io.mateu.workflow.analysis.ConnectorRules;
import io.mateu.workflow.analysis.DefinitionSchemas;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Each fixture document generates exactly its golden file, which is valid against {@code connector-schema.json}
 * and the connector rules. To accept a deliberate change, run with {@code -Dconnectorgen.updateGolden=true} and
 * review the diff.
 */
class GoldenFilesTest {

    static final Path RESOURCES = Path.of("src/test/resources");
    static final Path SCHEMA = Path.of("../integration-connectors/src/main/resources/connector-schema.json");

    @ParameterizedTest
    @CsvSource({
            "petstore.yaml, petstore.ecconnector, petstore, ''",
            "reservations-oauth2.yaml, reservations.ecconnector, acme-reservations, ''",
            "messaging-apikey.json, messaging.ecconnector, '', ''",
            "reservations-oauth2.yaml, reservations-write.ecconnector, acme-reservations, createReservation;reservations.addNote"})
    void generatesTheGoldenFile(String spec, String golden, String id, String operations) throws Exception {
        var options = GenerationOptions.defaults().withId(id.isEmpty() ? null : id)
                .withOperations(ConnectorGeneratorCli.set(operations.replace(';', ',')));
        var generated = OpenApiConnectorGenerator.generate(fixture(spec), options);

        var goldenFile = RESOURCES.resolve("golden").resolve(golden);
        if (Boolean.getBoolean("connectorgen.updateGolden")) {
            Files.writeString(goldenFile, generated.text(), StandardCharsets.UTF_8);
        }
        assertThat(generated.text()).isEqualTo(Files.readString(goldenFile, StandardCharsets.UTF_8));

        // The file reads back as the document, which the rules and the published schema accept.
        var reread = new YAMLMapper().readValue(generated.text(), Map.class);
        assertThat(reread).isEqualTo(new ObjectMapper().convertValue(generated.document(), Map.class));
        assertThat(ConnectorRules.documentProblems(reread, golden)).isEmpty();
        var schema = DefinitionSchemas.registry().getSchema(Files.readString(SCHEMA), InputFormat.JSON);
        assertThat(schema.validate(new ObjectMapper().writeValueAsString(reread), InputFormat.JSON)).isEmpty();
    }

    static OpenApiSpec fixture(String name) {
        return new SpecLoader(SpecLoader.FetchPolicy.strict()).load(RESOURCES.resolve("openapi").resolve(name).toString());
    }

    static final Set<String> FIXTURES = Set.of("petstore.yaml", "reservations-oauth2.yaml", "messaging-apikey.json");
}
