package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.security.signing.EnvelopeVerifier;
import io.mateu.workflow.security.signing.ProducerSigning;
import io.mateu.workflow.security.signing.SignedEnvelope;
import io.mateu.workflow.security.signing.SigningKeys;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.messaging.Message;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The engine signs what it sends its own command topics, and only those. */
class PartitionedEventsSigningTest {

    @Test
    void aCommandTopicRecordCarriesAnEnvelopeThatVerifiesAndAnInternalOneDoesNot() {
        var keys = SigningKeys.generated();
        var signing = new ProducerSigning(keys, "eventconductor", "eventconductor", Duration.ofMinutes(5));
        var bridge = mock(StreamBridge.class);
        when(bridge.send(any(String.class), any(Object.class))).thenReturn(true);
        var event = new MessageReceived("approved", "INV-1", List.of());

        PartitionedEvents.send(bridge, "messages", event, null, signing);
        PartitionedEvents.send(bridge, "outbox", event, null, signing);

        var captor = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(bridge).send(eq("messages"), captor.capture());
        var header = ((Message<?>) captor.getValue()).getHeaders().get(SignedEnvelope.HEADER);
        var verifier = new EnvelopeVerifier("eventconductor",
                List.of(new EnvelopeVerifier.Producer("eventconductor", keys::publicJwks, true)), null, null, Clock.systemUTC());
        assertThat(verifier.verify(new String((byte[]) header, StandardCharsets.UTF_8), event).valid()).isTrue();

        var internal = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(bridge).send(eq("outbox"), internal.capture());
        assertThat(internal.getValue() instanceof Message<?> m && m.getHeaders().containsKey(SignedEnvelope.HEADER)).isFalse();
    }
}
