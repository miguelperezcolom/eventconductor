package io.mateu.workflow.infra.security;

import io.mateu.workflow.dtos.events.integration.RetryStepExecutionRequested;
import io.mateu.workflow.dtos.events.integration.RetryProcessRequested;
import io.mateu.workflow.dtos.events.integration.RetryFromStepRequested;
import io.mateu.workflow.dtos.events.integration.RestartProcessRequested;
import io.mateu.workflow.dtos.events.integration.CompleteStepManuallyRequested;
import io.mateu.workflow.application.out.DeadLetterPublisher;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.SignedEnvelope;
import io.mateu.workflow.security.signing.SigningKeys;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The check on the engine's command topics: off, warn, enforce; the identity comes from the envelope only. */
class InboundAuthenticityTest {

    static final SigningKeys ENGINE = SigningKeys.generated();
    static final SigningKeys BILLING = SigningKeys.generated();

    final List<String> parked = new ArrayList<>();
    final DeadLetterPublisher deadLetters = new DeadLetterPublisher() {
        public void park(DomainEvent event, Throwable cause, String source) {
            parked.add(source + ": " + cause.getMessage());
        }

        public void parkUnreadable(byte[] payload, Throwable cause, String source) {
        }
    };

    InboundAuthenticity check(SecurityContextProperties.Mode mode) {
        var inbound = new SecurityContextProperties.Inbound();
        inbound.setMode(mode);
        var billing = new SecurityContextProperties.Producer();
        billing.setPublicKeys(Map.of(BILLING.current().getKeyID(), pem(BILLING)));
        inbound.setProducers(Map.of("billing", billing));
        var beans = new StaticListableBeanFactory();
        beans.addBean("deadLetters", deadLetters);
        return new InboundAuthenticity(inbound, InboundAuthenticity.verifier(inbound, ENGINE, "engine", null, List.of()),
                beans.getBeanProvider(DeadLetterPublisher.class));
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

    static final ProcessCreationRequested FORGED_CALLER = new ProcessCreationRequested("invoice", "INV-1",
            List.of(new Variable("amount", "42")), null, new AuthorizationContext("ceo", List.of(), List.of("admin")));

    static String sign(SigningKeys keys, String issuer, Object event, Initiator user) {
        return SignedEnvelope.sign(keys, issuer, "eventconductor", event, user, null, Duration.ofMinutes(5));
    }

    @Test
    void enforceProcessesASignedCommandAsTheProducerAndParksTheRestWithTheReason() {
        var check = check(SecurityContextProperties.Mode.ENFORCE);
        var message = new MessageReceived("approved", "INV-1", List.of());

        var admitted = check.admit(List.of(FORGED_CALLER, message, FORGED_CALLER),
                java.util.Arrays.asList(sign(BILLING, "billing", FORGED_CALLER, null), null,
                        sign(SigningKeys.generated(), "billing", FORGED_CALLER, null)), "upstream");

        // The caller the payload claimed (ceo, admin) is gone: the request is billing's.
        var creation = (ProcessCreationRequested) admitted.get(0);
        assertThat(Initiator.of(creation.caller(), List.of())).isEqualTo(Initiator.service("producer:billing"));
        assertThat(admitted.get(1)).isNull();
        assertThat(admitted.get(2)).isNull();
        assertThat(parked).containsExactly("upstream: Refused on 'upstream': unsigned",
                "upstream: Refused on 'upstream': bad signature (producer billing)");
    }

    @Test
    void theEngineAssertsTheUserItVerifiedAtItsDoor() {
        var ana = new Initiator("user", "ana", List.of("agent"), List.of(), Map.of());

        var admitted = check(SecurityContextProperties.Mode.ENFORCE).admit(List.of(FORGED_CALLER),
                List.of(sign(ENGINE, "engine", FORGED_CALLER, ana)), "upstream");

        assertThat(((ProcessCreationRequested) admitted.getFirst()).caller().subject()).isEqualTo("ana");
    }

    @Test
    void warnProcessesWhatFailsAsItCameAndOffChecksNothing() {
        var warned = check(SecurityContextProperties.Mode.WARN).admit(List.of(FORGED_CALLER),
                java.util.Collections.singletonList(null), "upstream");
        assertThat(warned).containsExactly(FORGED_CALLER);
        assertThat(parked).isEmpty();

        var off = check(SecurityContextProperties.Mode.OFF);
        assertThat(off.active()).isFalse();
        assertThat(off.admit(List.of(FORGED_CALLER), null, "upstream")).containsExactly(FORGED_CALLER);
    }

    @Test
    void aTopicMayHaveAModeOfItsOwn() {
        var inbound = new SecurityContextProperties.Inbound();
        var topic = new SecurityContextProperties.Topic();
        topic.setMode(SecurityContextProperties.Mode.ENFORCE);
        inbound.setTopics(Map.of("messages", topic));

        assertThat(inbound.modeOf("messages")).isEqualTo(SecurityContextProperties.Mode.ENFORCE);
        assertThat(inbound.modeOf("upstream")).isEqualTo(SecurityContextProperties.Mode.OFF);
    }

    @Test
    void theEnvelopeIsReadFromRawOrMappedRecordHeaders() {
        var raw = new RecordHeaders();
        raw.add(SignedEnvelope.HEADER, "abc.def.ghi".getBytes(StandardCharsets.UTF_8));

        assertThat(InboundAuthenticity.envelopeOf(raw)).isEqualTo("abc.def.ghi");
        assertThat(InboundAuthenticity.envelopeOf(Map.of(SignedEnvelope.HEADER, "\"abc.def.ghi\""))).isEqualTo("abc.def.ghi");
        assertThat(InboundAuthenticity.envelopeOf(Map.of())).isNull();
    }

    @Test
    void onBehalfOfIsATrustedProducersWordOnly() {
        var ana = new Initiator(Initiator.USER, "ana", null, null, null);
        var creation = new ProcessCreationRequested("wf", "k", List.of(), null, AuthorizationContext.SYSTEM)
                .withOnBehalfOf(ana);
        var service = Initiator.service("producer:crm");
        assertThat(((ProcessCreationRequested) InboundAuthenticity.as(creation, service, false)).onBehalfOf()).isNull();
        assertThat(((ProcessCreationRequested) InboundAuthenticity.as(creation, Initiator.SYSTEM, true)).onBehalfOf())
                .isEqualTo(ana);
    }

    /** Who asks to pick a process up is the engine's word; any other producer asks for it itself. */
    @Test
    void whoAskedForAnOperationIsTheProducerUnlessTheEngineSaysSo() {
        var ceo = new AuthorizationContext("ceo", List.of(), List.of("admin"));
        List<DomainEvent> claimed = List.of(new RetryProcessRequested("p1", ceo), new RestartProcessRequested("p1", ceo),
                new RetryStepExecutionRequested("s1", "p1", ceo),
                new CompleteStepManuallyRequested("p1", "s1", List.of(), "by phone", "ceo", ceo),
                new RetryFromStepRequested("p1", "pay", "again", "ceo", ceo));
        var check = check(SecurityContextProperties.Mode.ENFORCE);

        var billings = check.admit(claimed, claimed.stream().map(e -> sign(BILLING, "billing", e, null)).toList(), "upstream");
        assertThat(billings).hasSize(5).extracting("caller")
                .containsOnly(new AuthorizationContext("producer:billing", List.of(), List.of()));

        var engines = check.admit(claimed, claimed.stream().map(e -> sign(ENGINE, "engine", e, null)).toList(), "upstream");
        assertThat(engines).isEqualTo(claimed);
    }
}
