package io.mateu.workflow.e2e;

import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.security.InboundAuthenticity;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.SignedEnvelope;
import io.mateu.workflow.security.signing.SigningKeys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Inbound authenticity on the engine's command topics, on JPA (design/security-context.md, phase 2): the record's
 * envelope decides who a process runs for, never the fields of the message; what fails under enforce is not processed.
 */
class InboundAuthenticityJpaE2eTest extends AbstractJpaE2eTest {

    static final SigningKeys BILLING = SigningKeys.generated();

    @DynamicPropertySource
    static void inbound(DynamicPropertyRegistry registry) throws Exception {
        var key = ((com.nimbusds.jose.jwk.ECKey) BILLING.current()).toECPublicKey();
        registry.add("workflow.security.inbound.mode", () -> "enforce");
        registry.add("workflow.security.inbound.producers.billing.public-keys." + BILLING.current().getKeyID(),
                () -> "-----BEGIN PUBLIC KEY-----\n" + java.util.Base64.getMimeEncoder().encodeToString(key.getEncoded())
                        + "\n-----END PUBLIC KEY-----");
    }

    @Autowired InboundAuthenticity inbound;
    @Autowired SigningKeys engineKeys;

    static final AuthorizationContext CLAIMED = new AuthorizationContext("ceo", List.of("*"), List.of("admin"));

    private void deliver(ProcessCreationRequested event, String envelope) {
        inbound.admit(List.of(event), Arrays.asList(envelope), "upstream").stream()
                .filter(java.util.Objects::nonNull)
                .forEach(admitted -> processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(admitted)));
    }

    static ProcessCreationRequested start(String businessKey) {
        return new ProcessCreationRequested("child-flow", businessKey, List.of(), null, CLAIMED);
    }

    static String signed(SigningKeys keys, String issuer, Object event, Initiator user) {
        return SignedEnvelope.sign(keys, issuer, "eventconductor", event, user, null, Duration.ofMinutes(5));
    }

    @Test
    void aProducersMessageRunsForTheProducerNotForTheCallerItsFieldsClaim() {
        worker.on("child-work", TestWorker.succeed());
        var event = start("inbound-billing");

        deliver(event, signed(BILLING, "billing", event, null));

        awaitStatus("inbound-billing", ProcessStatus.COMPLETED);
        assertThat(process("inbound-billing").getInitiator()).isEqualTo(Initiator.service("producer:billing"));
    }

    @Test
    void theEngineMayAssertTheUserItVerifiedAnUntrustedProducerMayNot() {
        worker.on("child-work", TestWorker.succeed());
        var ana = new Initiator(Initiator.USER, "ana", List.of("agent"), List.of(), Map.of());
        var viaEngine = start("inbound-engine");
        var viaBilling = start("inbound-asserted");

        deliver(viaEngine, signed(engineKeys, "eventconductor", viaEngine, ana));
        deliver(viaBilling, signed(BILLING, "billing", viaBilling, ana));

        awaitStatus("inbound-engine", ProcessStatus.COMPLETED);
        assertThat(process("inbound-engine").getInitiator()).isEqualTo(ana);
        assertThat(processRepository.findAll()).noneMatch(p -> "inbound-asserted".equals(p.getBusinessKey()));
    }

    @Test
    void unsignedForgedExpiredAndReplayedMessagesStartNothing() {
        worker.on("child-work", TestWorker.succeed());
        var unsigned = start("inbound-unsigned");
        var forged = start("inbound-forged");
        var expired = start("inbound-expired");
        var replayed = start("inbound-replayed");
        var once = signed(BILLING, "billing", replayed, null);

        deliver(unsigned, null);
        deliver(forged, signed(SigningKeys.generated(), "billing", forged, null));
        deliver(expired, SignedEnvelope.sign(BILLING, "billing", "eventconductor", expired, null, null, Duration.ofMinutes(-5)));
        deliver(replayed, once);
        awaitStatus("inbound-replayed", ProcessStatus.COMPLETED);
        var before = processRepository.findAll().size();
        deliver(replayed, once);

        assertThat(processRepository.findAll()).extracting(p -> p.getBusinessKey())
                .doesNotContain("inbound-unsigned", "inbound-forged", "inbound-expired");
        assertThat(processRepository.findAll()).hasSize(before);
    }
}
