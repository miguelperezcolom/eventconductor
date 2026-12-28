package io.mateu.workflow.infra.security;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import io.mateu.workflow.application.out.DeadLetterPublisher;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.events.integration.CompleteStepManuallyRequested;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.events.integration.RestartProcessRequested;
import io.mateu.workflow.dtos.events.integration.RetryFromStepRequested;
import io.mateu.workflow.dtos.events.integration.RetryProcessRequested;
import io.mateu.workflow.dtos.events.integration.RetryStepExecutionRequested;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.EnvelopeVerifier;
import io.mateu.workflow.security.signing.ProducerSigningAutoConfiguration;
import io.mateu.workflow.security.signing.RemoteJwks;
import io.mateu.workflow.security.signing.SignedEnvelope;
import io.mateu.workflow.security.signing.SigningKeys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The check every message on a command topic passes before the engine acts on it (design/security-context.md,
 * phase 2): its {@link SignedEnvelope} — the {@value SignedEnvelope#HEADER} record header — must come from a
 * registered producer, for this engine, unexpired, unseen, about this message. Per topic:
 *
 * <ul>
 *   <li>{@code off}: nothing is checked (whoever can write to the topic is trusted, as before);</li>
 *   <li>{@code warn}: a message that fails is logged and processed as it came;</li>
 *   <li>{@code enforce}: a message that fails is parked on the dead-letter topic with the reason, never processed.</li>
 * </ul>
 *
 * <p>A message that passes is processed as the identity the envelope establishes — never the one its own fields
 * claim: a creation request's {@code caller} is replaced by it (the end user a trusted producer asserted, the user
 * token it carried, or the producer itself as a {@code service}).
 */
@Slf4j
public class InboundAuthenticity {

    private final SecurityContextProperties.Inbound properties;
    private final EnvelopeVerifier verifier;
    private final ObjectProvider<DeadLetterPublisher> deadLetters;

    public InboundAuthenticity(SecurityContextProperties.Inbound properties, EnvelopeVerifier verifier,
                               ObjectProvider<DeadLetterPublisher> deadLetters) {
        this.properties = properties;
        this.verifier = verifier;
        this.deadLetters = deadLetters;
    }

    /** Builds the verifier: the configured producers plus the engine itself, trusted to assert the users it verified. */
    public static EnvelopeVerifier verifier(SecurityContextProperties.Inbound properties, SigningKeys engineKeys,
                                            String engineIssuer, EngineBearerTokens tokens,
                                            List<String> allowedClaims) {
        var producers = new ArrayList<EnvelopeVerifier.Producer>();
        producers.add(new EnvelopeVerifier.Producer(engineIssuer, engineKeys::publicJwks, true));
        properties.getProducers().forEach((name, producer) -> {
            if (name.equals(engineIssuer)) return;
            if (producer.getJwksUri() != null && !producer.getJwksUri().isBlank()) {
                producers.add(new EnvelopeVerifier.Producer(name, new RemoteJwks(producer.getJwksUri(), null),
                        producer.isTrustedToAssertUsers()));
            } else {
                var keys = new ArrayList<JWK>();
                producer.getPublicKeys().forEach((kid, pem) -> keys.add(publicKey(name, kid, pem)));
                var set = new JWKSet(keys);
                producers.add(new EnvelopeVerifier.Producer(name, () -> set, producer.isTrustedToAssertUsers()));
            }
        });
        java.util.function.Function<String, Initiator> userTokens = tokens == null || !tokens.configured() ? null
                : token -> Initiator.of(tokens.verifier().verify(token, properties.getUserTokenGrace()), allowedClaims);
        return new EnvelopeVerifier(properties.getAudience(), producers, properties.getClockSkew(), userTokens,
                Clock.systemUTC());
    }

    /** A SubjectPublicKeyInfo PEM (RSA or EC P-256/384/521) as a JWK with {@code kid}; JDK only, no BouncyCastle. */
    static JWK publicKey(String producer, String kid, String pem) {
        try {
            var der = java.util.Base64.getMimeDecoder().decode(pem.replaceAll("-----[A-Z ]+-----", "").replaceAll("\\s", ""));
            var spec = new java.security.spec.X509EncodedKeySpec(der);
            try {
                var rsa = (java.security.interfaces.RSAPublicKey) java.security.KeyFactory.getInstance("RSA").generatePublic(spec);
                return new com.nimbusds.jose.jwk.RSAKey.Builder(rsa).keyID(kid).build();
            } catch (java.security.spec.InvalidKeySpecException notRsa) {
                var ec = (java.security.interfaces.ECPublicKey) java.security.KeyFactory.getInstance("EC").generatePublic(spec);
                return new com.nimbusds.jose.jwk.ECKey.Builder(com.nimbusds.jose.jwk.Curve.forECParameterSpec(ec.getParams()), ec)
                        .keyID(kid).build();
            }
        } catch (Exception e) {
            throw new IllegalArgumentException("Producer " + producer + ": public key " + kid + " is not a PEM RSA or EC public key", e);
        }
    }

    /** The verifier, for the other checks that believe the same producers (event authcontexts). */
    public EnvelopeVerifier verifier() {
        return verifier;
    }

    /** Whether any command topic is checked at all: when not, the consumers skip this entirely. */
    public boolean active() {
        return properties.getMode() != SecurityContextProperties.Mode.OFF
                || properties.getTopics().values().stream().anyMatch(t -> t.getMode() != null
                        && t.getMode() != SecurityContextProperties.Mode.OFF);
    }

    /**
     * The events of a poll batch as they may be processed, in order and in their places, as the identity their
     * envelopes establish; a refused event is parked and its place is null.
     *
     * @param envelopes each event's {@value SignedEnvelope#HEADER} header value, in the same order (null: none)
     */
    public List<DomainEvent> admit(List<DomainEvent> events, List<String> envelopes, String topic) {
        return admit(events, envelopes, null, topic);
    }

    /**
     * @param deliveries each event's record coordinates (topic-partition-offset), so that a redelivered record is
     *                   not taken for a replay; null when not known
     */
    public List<DomainEvent> admit(List<DomainEvent> events, List<String> envelopes, List<String> deliveries,
                                   String topic) {
        var mode = properties.modeOf(topic);
        if (mode == SecurityContextProperties.Mode.OFF) return events;
        var admitted = new ArrayList<DomainEvent>(events.size());
        for (int i = 0; i < events.size(); i++) {
            var event = events.get(i);
            var envelope = envelopes == null || i >= envelopes.size() ? null : envelopes.get(i);
            var delivery = deliveries == null || i >= deliveries.size() ? null : deliveries.get(i);
            var result = verifier.verify(envelope, event, delivery);
            if (result.valid()) {
                admitted.add(as(event, result.identity(), verifier.trusted(result.producer())));
                continue;
            }
            if (mode == SecurityContextProperties.Mode.WARN) {
                log.warn("Message on '{}' would be refused ({}): {} — processed (inbound mode warn)", topic,
                        result.reason(), event.getClass().getSimpleName());
                admitted.add(event);
                continue;
            }
            log.error("Refused a {} on '{}': {} — parked on the dead-letter topic", event.getClass().getSimpleName(),
                    topic, result.reason());
            var parking = deadLetters.getIfAvailable();
            if (parking != null) parking.park(event, new InboundMessageRefusedException(topic, result.reason()), topic);
            admitted.add(null);
        }
        return admitted;
    }

    /** The event as {@code identity} sent it: a creation request's caller is that identity, whatever it said. */
    static DomainEvent as(DomainEvent event, Initiator identity, boolean trusted) {
        if (event instanceof ProcessCreationRequested creation) {
            var asIdentity = creation.withCaller(identity == null ? null : identity.toCaller());
            // Who it is on behalf of is a trusted producer's word (the engine's own trigger starts), nobody else's.
            return trusted ? asIdentity : asIdentity.withOnBehalfOf(null);
        }
        // Who asked for an operation is a trusted producer's word (the engine's own doors); anybody else asked for it
        // itself.
        return trusted ? event : askedBy(event, identity == null ? null : AuthorizationContext.carried(identity.toCaller()));
    }

    private static DomainEvent askedBy(DomainEvent event, AuthorizationContext caller) {
        return switch (event) {
            case RetryProcessRequested e -> new RetryProcessRequested(e.processId(), caller);
            case RestartProcessRequested e -> new RestartProcessRequested(e.processId(), caller);
            case RetryStepExecutionRequested e -> new RetryStepExecutionRequested(e.stepExecutionId(), e.processId(), caller);
            case CompleteStepManuallyRequested e -> new CompleteStepManuallyRequested(e.processId(), e.stepExecutionId(),
                    e.outputVariables(), e.reason(), e.requestedBy(), caller);
            case RetryFromStepRequested e -> new RetryFromStepRequested(e.processId(), e.stepId(), e.reason(),
                    e.requestedBy(), caller);
            default -> event;
        };
    }

    /** An envelope header value as Kafka handed it over (bytes, or a String from a header mapper). */
    public static String headerValue(Object value) {
        if (value instanceof byte[] bytes) return new String(bytes, StandardCharsets.UTF_8);
        if (value instanceof String text) {
            // A String header mapped from JSON arrives quoted.
            return text.length() > 1 && text.startsWith("\"") && text.endsWith("\"") ? text.substring(1, text.length() - 1) : text;
        }
        return null;
    }

    /** Per-record envelope values out of a batch message's per-record headers (mapped or raw). */
    @SuppressWarnings("unchecked")
    public static String envelopeOf(Object recordHeaders) {
        if (recordHeaders instanceof Map<?, ?> mapped) {
            return headerValue(((Map<String, ?>) mapped).get(SignedEnvelope.HEADER));
        }
        if (recordHeaders instanceof org.apache.kafka.common.header.Headers raw) {
            var header = raw.lastHeader(SignedEnvelope.HEADER);
            return header == null ? null : headerValue(header.value());
        }
        return null;
    }
}
