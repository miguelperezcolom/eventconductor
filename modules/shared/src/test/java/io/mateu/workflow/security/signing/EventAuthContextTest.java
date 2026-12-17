package io.mateu.workflow.security.signing;

import io.mateu.workflow.dtos.events.integration.ExternalEventRequested;
import io.mateu.workflow.events.CloudEventMessages;
import io.mateu.workflow.security.Initiator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A PUBLISH_EVENT carries who the process runs for, signed when the sender signs, verifiable by a consumer. */
class EventAuthContextTest {

    static final Initiator ANA = new Initiator(Initiator.USER, "ana", List.of("agent"), List.of(), Map.of());

    @AfterEach
    void uninstall() {
        ProducerSigning.install(null);
    }

    static ExternalEventRequested event() {
        return new ExternalEventRequested("se-1", "bookings", "booking.confirmed", "BK-1", "binary",
                "{\"bookingId\":\"BK-1\"}", "p-1", "wd", "announce", "BK-1", "2026-12-17T10:00:00Z").withAuthContext(ANA);
    }

    @Test
    void theAuthcontextTravelsAsCloudEventsAttributesAndIsSignedWhenTheSenderSigns() {
        assertThat(CloudEventMessages.attributes(event())).containsEntry("authtype", "user").containsEntry("authid", "ana")
                .doesNotContainKey("ecauth");

        var keys = SigningKeys.generated();
        ProducerSigning.install(new ProducerSigning(keys, "eventconductor", "eventconductor", Duration.ofMinutes(5), true));
        var message = CloudEventMessages.messageFor(event(), "binary");
        var h = message.getHeaders();

        var verifier = new EnvelopeVerifier("eventconductor",
                List.of(new EnvelopeVerifier.Producer("eventconductor", keys::publicJwks, true)), null, null, null);
        var signed = EventAuthContext.signed((String) h.get("ce_id"), (String) h.get("ce_source"), (String) h.get("ce_type"),
                (String) h.get("ce_subject"), (String) h.get("ce_authtype"), (String) h.get("ce_authid"),
                new String(message.getPayload()));
        var result = verifier.verify((String) h.get("ce_ecauth"), signed, "d1");
        assertThat(result.reason()).isNull();
        assertThat(result.valid()).isTrue();
        assertThat(result.identity().subject()).isEqualTo("ana");
        // The same delivery again, its JSON re-serialised, still matches; changed data does not.
        assertThat(verifier.verify((String) h.get("ce_ecauth"), EventAuthContext.signed((String) h.get("ce_id"),
                (String) h.get("ce_source"), (String) h.get("ce_type"), (String) h.get("ce_subject"), "user", "ana",
                "{ \"bookingId\" : \"BK-1\" }"), "d1").valid()).isTrue();
        assertThat(verifier.verify((String) h.get("ce_ecauth"), EventAuthContext.signed((String) h.get("ce_id"),
                (String) h.get("ce_source"), (String) h.get("ce_type"), (String) h.get("ce_subject"), "user", "ceo",
                new String(message.getPayload())), "third").reason()).startsWith("digest mismatch");
    }

    @Test
    void authtypesMapToInitiators() {
        assertThat(EventAuthContext.typeOf(Initiator.SYSTEM)).isEqualTo("system");
        assertThat(EventAuthContext.typeOf(Initiator.service("x"))).isEqualTo("service_account");
        assertThat(EventAuthContext.initiatorOf("service_account", "webhook:stripe")).isEqualTo(Initiator.service("webhook:stripe"));
        assertThat(EventAuthContext.initiatorOf("user", null)).isNull();
        assertThat(EventAuthContext.initiatorOf("weird", "x")).isNull();
    }
}
