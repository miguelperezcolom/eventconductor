package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** PUBLISH_EVENT, WAIT_FOR_MESSAGE and triggers that name an operation of an AsyncAPI 3.0 or 2.6 document. */
class AsyncApiResolverTest {

    static final YAMLMapper YAML = new YAMLMapper();
    final AsyncApiResolver resolver = new AsyncApiResolver(new SpecResolver(new SpecsProperties(),
            AsyncApiResolverTest.class.getClassLoader()));

    static WorkflowDefinition definition(String triggers, String steps) throws IOException {
        return YAML.readValue("""
                id: bookings
                name: Bookings
                version: 1
                """ + (triggers.isBlank() ? "" : "triggers:\n" + triggers.strip().indent(2)) + """
                steps:
                  - id: start
                    type: START
                    name: Start
                """ + steps.strip().indent(2), WorkflowDefinition.class);
    }

    WorkflowDefinition expanded(String triggers, String steps) throws IOException {
        return resolver.expand(definition(triggers, steps));
    }

    static final String PUBLISH = """
            - id: ask
              type: PUBLISH_EVENT
              name: Ask for the booking
              preconditionStepId: start
              event:
                asyncapi: bookings-events.yaml
                operation: requestBooking
                payload: { bookingId: "${bookingId}", guest: "${guest}", nights: 3 }
            """;

    @Test
    void aPublishTakesDestinationTypeAndKeyFromTheOperation() throws IOException {
        var event = expanded("", PUBLISH).steps().get(1).event();
        assertThat(event.destination()).isEqualTo("booking-requests");
        assertThat(event.type()).isEqualTo("com.acme.booking.requested");
        assertThat(event.key()).isEqualTo("${bookingId}");
        assertThat(event.asyncapiSha256()).hasSize(64);
        assertThat(event.asyncapi()).isEqualTo("bookings-events.yaml");
    }

    @Test
    void theStepsOwnDestinationTypeAndKeyWin() throws IOException {
        var event = expanded("", PUBLISH.replace("operation: requestBooking",
                "operation: requestBooking\n    destination: other\n    type: com.acme.other\n    key: \"${guest}\"")).steps().get(1).event();
        assertThat(event.destination()).isEqualTo("other");
        assertThat(event.type()).isEqualTo("com.acme.other");
        assertThat(event.key()).isEqualTo("${guest}");
    }

    @Test
    void aLiteralPayloadIsCheckedAgainstTheMessageSchema() {
        assertThatThrownBy(() -> expanded("", PUBLISH.replace("guest: \"${guest}\", nights: 3", "nights: \"three\", room: 4")))
                .hasMessageContaining("event.payload.guest is required")
                .hasMessageContaining("event.payload.room is not in the schema")
                .hasMessageContaining("event.payload.nights is string three, the schema says integer");
    }

    @Test
    void theAsyncApi3ReplyFillsTheAwaitReply() throws IOException {
        var step = expanded("", PUBLISH + """
                  awaitReply: {}
                """).steps().get(1);
        var await = step.awaitReply();
        assertThat(await.messageName()).isEqualTo("com.acme.booking.confirmed");
        assertThat(await.correlationExpression()).isEqualTo("bookingId");
        assertThat(await.onEvent().destination()).isEqualTo("booking-replies");
        assertThat(await.onEvent().type()).isEqualTo("com.acme.booking.confirmed");
        assertThat(await.onEvent().correlationKey()).isEqualTo("${data.bookingId}");
    }

    @Test
    void aWaitTakesDestinationTypeAndCorrelationFromTheOperation() throws IOException {
        var wait = expanded("", """
                - id: wait
                  type: WAIT_FOR_MESSAGE
                  name: Room changed
                  preconditionStepId: start
                  onEvent: { asyncapi: bookings-events.yaml, operation: onRoomChanged }
                """).steps().get(1).onEvent();
        assertThat(wait.destination()).isEqualTo("room-changes");
        assertThat(wait.type()).isEqualTo("com.acme.room.changed");
        assertThat(wait.correlationKey()).isEqualTo("${extensions.roomId}");
    }

    @Test
    void aTriggerGetsItsSourceABusinessKeyAndThePayloadSchema() throws IOException {
        var trigger = expanded("""
                - id: requested
                  asyncapi: bookings-events.yaml
                  operation: onBookingRequested
                  variables: { guest: "${data.guest}" }
                """, "").triggers().get(0);
        assertThat(trigger.destination()).isEqualTo("booking-requests");
        assertThat(trigger.type()).isEqualTo("com.acme.booking.requested");
        assertThat(trigger.businessKey()).isEqualTo("bookings-${data.bookingId}");
        assertThat(trigger.messageSchema()).containsKey("allOf").containsKey("components");
        // The message schema is what an event is checked against when it arrives.
        assertThat(io.mateu.workflow.domain.services.MessageSchemas.problems(trigger.messageSchema(),
                Map.of("bookingId", "B-1", "guest", "Ana", "nights", 2))).isEmpty();
        assertThat(io.mateu.workflow.domain.services.MessageSchemas.problems(trigger.messageSchema(),
                Map.of("bookingId", "B-1", "nights", 0))).anySatisfy(p -> assertThat(p).contains("guest"))
                .anySatisfy(p -> assertThat(p).contains("nights"));
    }

    @Test
    void asyncApi26OperationsAreFoundByOperationId() throws IOException {
        var trigger = expanded("""
                - id: checkin
                  asyncapi: legacy-events.yaml
                  operation: guestCheckedIn
                """, "").triggers().get(0);
        assertThat(trigger.destination()).isEqualTo("checkins");
        assertThat(trigger.type()).isEqualTo("GuestCheckedIn");
        assertThat(trigger.businessKey()).isEqualTo("bookings-${data.stay.id}");
        assertThatThrownBy(() -> expanded("""
                - id: bad
                  asyncapi: legacy-events.yaml
                  operation: badChannel
                """, "")).hasMessageContaining("x-eventconductor-destination");
        assertThatThrownBy(() -> expanded("""
                - id: none
                  asyncapi: legacy-events.yaml
                  operation: nope
                """, "")).hasMessageContaining("no operation with operationId 'nope'");
    }

    @Test
    void definitionsWithoutAsyncApiAreLeftAlone() throws IOException {
        var plain = definition("", """
                - id: end
                  type: END
                  name: End
                  preconditionStepId: start
                """);
        assertThat(resolver.expand(plain)).isSameAs(plain);
        assertThat(List.of(plain.steps().get(1).id())).containsExactly("end");
    }
}
