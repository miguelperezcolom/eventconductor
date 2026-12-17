package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.EventAuthContext;
import io.mateu.workflow.security.signing.SignedEnvelope;
import io.mateu.workflow.security.signing.SigningKeys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who an event-started process runs for, on JPA (design/security-context.md, phase 5): the event's CloudEvents
 * authcontext — only when its ecauth signature verifies or its source is trusted; otherwise the engine (system).
 */
class EventAuthContextJpaE2eTest extends AbstractJpaE2eTest {

    static final SigningKeys PMS = SigningKeys.generated();
    static final SigningKeys CRM = SigningKeys.generated();

    @DynamicPropertySource
    static void producers(DynamicPropertyRegistry registry) {
        registry.add("workflow.security.inbound.producers.pms.public-keys." + PMS.current().getKeyID(), () -> pem(PMS));
        registry.add("workflow.security.inbound.producers.pms.trusted-to-assert-users", () -> "true");
        registry.add("workflow.security.inbound.producers.crm.public-keys." + CRM.current().getKeyID(), () -> pem(CRM));
        registry.add("workflow.events.trusted-authcontext-sources", () -> "webhooks/*");
    }

    static String pem(SigningKeys keys) {
        try {
            var key = ((com.nimbusds.jose.jwk.ECKey) keys.current()).toECPublicKey();
            return "-----BEGIN PUBLIC KEY-----\n" + java.util.Base64.getMimeEncoder().encodeToString(key.getEncoded())
                    + "\n-----END PUBLIC KEY-----";
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Autowired InboundEventService inbound;

    static final Initiator ANA = new Initiator(Initiator.USER, "ana", null, null, null);

    private static InboundEvent booking(String id, String source, String bookingId, String authtype, String authid,
                                        SigningKeys keys, String issuer, Initiator asserted) {
        var data = "{\"bookingId\":\"" + bookingId + "\",\"nights\":2,\"channel\":\"web\"}";
        var extensions = new LinkedHashMap<String, String>();
        if (authtype != null) {
            extensions.put(EventAuthContext.TYPE, authtype);
            extensions.put(EventAuthContext.ID, authid);
        }
        if (keys != null) {
            extensions.put(EventAuthContext.SIGNATURE, SignedEnvelope.sign(keys, issuer, "eventconductor",
                    EventAuthContext.signed(id, source, "com.acme.booking.created", null, authtype, authid, data),
                    asserted, null, Duration.ofMinutes(5)));
        }
        return new InboundEvent("e2e-bookings", id, source, "com.acme.booking.created", null, null, bookingId,
                "application/json", data, extensions);
    }

    private Initiator initiatorOf(String bookingId) {
        awaitStatus("web-" + bookingId, ProcessStatus.COMPLETED);
        return process("web-" + bookingId).getInitiator();
    }

    @Test
    void aSignedAuthcontextFromATrustedProducerIsWhoTheProcessRunsFor() {
        inbound.receive(booking("ac-1", "pms/e2e", "AC-1", "user", "ana", PMS, "pms", ANA));
        assertThat(initiatorOf("AC-1")).isEqualTo(new Initiator(Initiator.USER, "ana", List.of(), List.of(), Map.of()));
    }

    @Test
    void anUntrustedProducersSignedEventIsTheProducersAndATrustedSourceIsBelieved() {
        inbound.receive(booking("ac-2", "crm/e2e", "AC-2", "service_account", "crm", CRM, "crm", null));
        inbound.receive(booking("ac-3", "webhooks/stripe", "AC-3", "service_account", "webhook:stripe", null, null, null));

        assertThat(initiatorOf("AC-2")).isEqualTo(Initiator.service("producer:crm"));
        assertThat(initiatorOf("AC-3").subject()).isEqualTo("webhook:stripe");
        assertThat(initiatorOf("AC-3").type()).isEqualTo(Initiator.SERVICE);
    }

    @Test
    void anUnsignedClaimOrAForgedSignatureIsNotBelievedAndTheProcessRunsAsTheEngine() {
        inbound.receive(booking("ac-4", "pms/e2e", "AC-4", "user", "ceo", null, null, null));
        inbound.receive(booking("ac-5", "pms/e2e", "AC-5", "user", "ceo", SigningKeys.generated(), "pms",
                new Initiator(Initiator.USER, "ceo", null, null, null)));

        assertThat(initiatorOf("AC-4")).isEqualTo(Initiator.SYSTEM);
        assertThat(initiatorOf("AC-5")).isEqualTo(Initiator.SYSTEM);
    }
}
