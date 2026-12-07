package io.mateu.workflow.integration.connectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.connectorgen.GenerationOptions;
import io.mateu.workflow.connectorgen.OpenApiConnectorGenerator;
import io.mateu.workflow.connectorgen.SpecLoader;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.services.HttpRequestRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A connector the OpenAPI generator (connector-generator) writes is one this module loads, registers and expands
 * — and the expansion renders the request the document describes.
 */
class GeneratedConnectorRoundTripTest {

    static final Path SPECS = Path.of("../connector-generator/src/test/resources/openapi");
    static final ObjectMapper JSON = new ObjectMapper();

    final ConnectorRegistry registry = new ConnectorRegistry();
    final ConnectorResolver resolver = new ConnectorResolver(registry);

    Connector generateAndLoad(String spec, String id) {
        var generated = OpenApiConnectorGenerator.generate(new SpecLoader(SpecLoader.FetchPolicy.strict())
                .load(SPECS.resolve(spec).toString()), GenerationOptions.defaults().withId(id));
        var connector = ConnectorParser.parse(generated.text(), generated.fileName());
        registry.register(connector);
        return connector;
    }

    @ParameterizedTest
    @ValueSource(strings = {"petstore.yaml", "reservations-oauth2.yaml", "messaging-apikey.json"})
    void everyGeneratedConnectorLoads(String spec) {
        var connector = generateAndLoad(spec, null);
        assertThat(registry.findLatest(connector.id())).contains(connector);
        assertThat(registry.failures()).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void anOperationExpandsAndRendersTheDocumentedRequest() throws IOException {
        generateAndLoad("reservations-oauth2.yaml", "acme-reservations");
        var definition = ConnectorResolverTest.definition("""
                operation: acme-reservations/createReservation
                auth: { credential: acme-reservations }
                input:
                  idempotencyKey: "${bookingId}"
                  propertyId: "${hotelId}"
                  guest: { name: "${guestName}", email: "${guestEmail}" }
                  arrival: "${arrival}"
                  departure: "${departure}"
                output:
                  reservationId: reservationId
                  reservationStatus: status
                """);

        var step = resolver.expand(definition).steps().get(1);
        var http = step.http();
        assertThat(http.operation()).isEqualTo("acme-reservations@1/createReservation");
        assertThat(http.operationTitle()).isEqualTo("Acme Hotels Reservations API · Create a reservation");
        assertThat(http.url()).isEqualTo("https://api.acme-hotels.example/reservations/v2/reservations");
        assertThat(http.output()).containsEntry("reservationId", "body.reservationId").containsEntry("reservationStatus", "body.status");
        assertThat(http.errors()).containsOnlyKeys("conflict", "validation_failed");
        // OAuth2 credentials reach a request as bearer tokens.
        assertThat(http.auth()).isEqualTo(Map.of("credential", "acme-reservations", "accepts", List.of("bearer")));
        assertThat(HttpRequestRenderer.problems(step)).isEmpty();

        var process = Process.builder().id("p").businessKey("BK").variables(List.of(new Variable("bookingId", "B-42"),
                new Variable("hotelId", "PMI-1"), new Variable("guestName", "Ana Ruiz"),
                new Variable("guestEmail", "ana@example.com"), new Variable("arrival", "2027-03-01"),
                new Variable("departure", "2027-03-04"))).build();
        var rendered = JSON.readTree(HttpRequestRenderer.render(step, process, "se-1"));
        assertThat(rendered.path("method").asText()).isEqualTo("POST");
        assertThat(rendered.path("headers").path("Idempotency-Key").asText()).isEqualTo("B-42");
        var body = JSON.readValue(rendered.path("body").asText(), Map.class);
        // notes was not given: left out, not sent as null.
        assertThat(body).isEqualTo(Map.of("propertyId", "PMI-1", "arrival", "2027-03-01", "departure", "2027-03-04",
                "guest", Map.of("name", "Ana Ruiz", "email", "ana@example.com")));
    }

    @Test
    void pathQueryAndFormBodiesRender() throws IOException {
        generateAndLoad("reservations-oauth2.yaml", "acme-reservations");
        generateAndLoad("messaging-apikey.json", "messaging");
        var process = Process.builder().id("p").businessKey("BK").variables(List.of(new Variable("hotelId", "PMI-1"),
                new Variable("phone", "+34 600 000 000"))).build();

        var availability = resolver.expand(ConnectorResolverTest.definition("""
                operation: acme-reservations/listAvailability
                auth: { credential: acme-reservations }
                input: { propertyId: "${hotelId}", arrival: "2027-03-01", departure: "2027-03-04" }
                """)).steps().get(1);
        var rendered = JSON.readTree(HttpRequestRenderer.render(availability, process, "se-2"));
        assertThat(rendered.path("url").asText()).isEqualTo("https://api.acme-hotels.example/reservations/v2/properties/PMI-1/availability");
        // room-type was not given: no query parameter.
        assertThat(rendered.path("query").toString()).isEqualTo("{\"arrival\":\"2027-03-01\",\"departure\":\"2027-03-04\"}");

        var sms = resolver.expand(ConnectorResolverTest.definition("""
                operation: messaging/sendMessage
                auth: { credential: messaging-pmi }
                input: { To: "${phone}", Body: "Your room is ready & waiting" }   # formEncode encodes them
                """)).steps().get(1);
        assertThat(sms.http().auth()).isEqualTo(Map.of("credential", "messaging-pmi", "accepts", List.of("api-key")));
        var form = JSON.readTree(HttpRequestRenderer.render(sms, process, "se-3"));
        // Percent-encoded by formEncode, and the optional fields not given (StatusCallback, ValidityPeriod) left out.
        assertThat(form.path("body").asText().split("&")).containsExactlyInAnyOrder(
                "To=%2B34%20600%20000%20000", "Body=Your%20room%20is%20ready%20%26%20waiting");
        assertThat(form.path("headers").path("Content-Type").asText()).isEqualTo("application/x-www-form-urlencoded");
    }
}
