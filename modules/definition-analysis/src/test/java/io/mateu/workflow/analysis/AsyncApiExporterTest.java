package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AsyncApiExporterTest {

    static final Map<String, Object> DEFINITION = Map.of(
            "id", "bookings", "name", "Bookings", "version", 3,
            "triggers", List.of(
                    Map.of("id", "requested", "destination", "booking-requests", "type", "com.acme.booking.requested",
                            "messageSchema", Map.of("type", "object", "required", List.of("bookingId"))),
                    Map.of("id", "nightly", "poll", Map.of("every", "PT1H"))),
            "steps", List.of(
                    Map.of("id", "start", "type", "START"),
                    Map.of("id", "ask", "type", "PUBLISH_EVENT",
                            "event", Map.of("destination", "payments", "type", "com.acme.payment.requested",
                                    "payload", Map.of("bookingId", "${bookingId}", "amount", 120, "currency", "EUR")),
                            "awaitReply", Map.of("messageName", "paid", "correlationExpression", "bookingId",
                                    "onEvent", Map.of("destination", "payments", "type", "com.acme.payment.captured"))),
                    Map.of("id", "room", "type", "ACTION", "task", "assign-room@2"),
                    Map.of("id", "sub", "type", "PROCESS", "steps", List.of(
                            Map.of("id", "wait", "type", "WAIT_FOR_MESSAGE",
                                    "onEvent", Map.of("destination", "checkins", "type", "com.acme.guest.checked-in"))))));

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @Test
    void aWorkflowBecomesAnAsyncApi3Document() {
        var doc = AsyncApiExporter.export(DEFINITION, task -> "assign-room@2".equals(task)
                ? AsyncApiExporter.taskInputSchema(Map.of("bookingId", Map.of("type", "STRING", "required", true),
                        "arrival", Map.of("type", "DATETIME")))
                : null);

        assertThat(doc.get("asyncapi")).isEqualTo("3.0.0");
        assertThat(map(doc.get("info"))).containsEntry("title", "Bookings").containsEntry("version", "3");
        var channels = map(doc.get("channels"));
        assertThat(channels).containsOnlyKeys("booking-requests", "payments", "task.assign-room", "checkins");
        assertThat(map(channels.get("payments"))).containsEntry("x-eventconductor-destination", "payments");

        var operations = map(doc.get("operations"));
        assertThat(operations).containsOnlyKeys("trigger-requested", "ask", "room", "sub.wait");
        assertThat(map(operations.get("trigger-requested"))).containsEntry("action", "receive");
        var ask = map(operations.get("ask"));
        assertThat(ask).containsEntry("action", "send").containsKey("reply");
        assertThat(map(ask.get("reply")).get("channel")).isEqualTo(Map.of("$ref", "#/channels/payments"));
        assertThat(map(operations.get("sub.wait"))).containsEntry("action", "receive");

        var messages = map(map(doc.get("components")).get("messages"));
        var requested = map(messages.get("com.acme.payment.requested"));
        assertThat(requested).containsEntry("name", "com.acme.payment.requested");
        var payload = map(requested.get("payload"));
        assertThat(map(payload.get("properties")).get("amount")).isEqualTo(Map.of("type", "integer"));
        assertThat(map(payload.get("properties")).get("bookingId")).isEqualTo(Map.of());
        assertThat(map(messages.get("com.acme.booking.requested")).get("payload"))
                .isEqualTo(Map.of("type", "object", "required", List.of("bookingId")));
        var task = map(map(messages.get("assign-room_2")).get("payload"));
        assertThat(task.get("required")).isEqualTo(List.of("bookingId"));
        assertThat(map(map(task.get("properties")).get("arrival"))).containsEntry("type", "string").containsEntry("format", "date-time");
    }

    @Test
    void anOperationLeftToItsAsyncApiDocumentIsReferenced() {
        var doc = AsyncApiExporter.export(Map.of("id", "w", "steps", List.of(
                Map.of("id", "send", "type", "PUBLISH_EVENT", "event", Map.of("asyncapi", "specs/events.yaml", "operation", "requestBooking")))),
                t -> null);
        assertThat(map(doc.get("operations")).get("send")).isEqualTo(Map.of("$ref", "specs/events.yaml#/operations/requestBooking"));
    }
}
