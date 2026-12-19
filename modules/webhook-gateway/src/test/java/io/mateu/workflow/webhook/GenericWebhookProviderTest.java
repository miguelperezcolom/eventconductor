package io.mateu.workflow.webhook;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GenericWebhookProviderTest {

    final GenericWebhookProvider provider = new GenericWebhookProvider();
    final byte[] body = "{\"orderId\": \"O-1\"}".getBytes(StandardCharsets.UTF_8);

    static WebhookGatewayProperties.Endpoint endpoint() {
        var endpoint = new WebhookGatewayProperties.Endpoint();
        endpoint.setDestination("partner-events");
        return endpoint;
    }

    @Test
    void readsTheAttributesFromTheCeHeadersByDefault() {
        var headers = Map.of("ce-type", "com.partner.order.changed", "ce-id", "evt-9", "ce-subject", "O-1",
                "content-type", "application/json; charset=utf-8");

        var event = provider.read("partner", endpoint(), headers, body);

        assertThat(event.type()).isEqualTo("com.partner.order.changed");
        assertThat(event.id()).isEqualTo("evt-9");
        assertThat(event.subject()).isEqualTo("O-1");
        assertThat(event.key()).isEqualTo("O-1");
        assertThat(event.source()).isEqualTo("partner");
        assertThat(event.dataContentType()).isEqualTo("application/json; charset=utf-8");
        assertThat(event.data()).isEqualTo("{\"orderId\": \"O-1\"}");
    }

    @Test
    void fallsBackToTheConfiguredTypeAndAFreshIdAndNeedsAType() {
        var endpoint = endpoint();
        endpoint.setType("com.partner.ping");
        endpoint.setSource("partner.example.com");

        var event = provider.read("partner", endpoint, Map.of(), body);
        assertThat(event.type()).isEqualTo("com.partner.ping");
        assertThat(event.source()).isEqualTo("partner.example.com");
        assertThat(event.id()).isNotBlank();
        assertThat(event.subject()).isNull();

        assertThatThrownBy(() -> provider.read("partner", endpoint(), Map.of(), body))
                .isInstanceOf(WebhookRejectedException.class)
                .satisfies(e -> assertThat(((WebhookRejectedException) e).status()).isEqualTo(400));
    }

    @Test
    void verifiesTheSignatureWhenASecretIsConfiguredInTheHeaderTheEndpointNames() {
        var endpoint = endpoint();
        endpoint.setSecret("s3cret");
        endpoint.setSignatureHeader("X-Partner-Signature");
        endpoint.setType("t");
        var headers = new HashMap<String, String>();
        headers.put("x-partner-signature", Signatures.hmacSha256Hex("s3cret", body).toUpperCase());

        assertThat(provider.read("partner", endpoint, headers, body).type()).isEqualTo("t");

        headers.put("x-partner-signature", "sha256=" + Signatures.hmacSha256Hex("other", body));
        assertThatThrownBy(() -> provider.read("partner", endpoint, headers, body))
                .satisfies(e -> assertThat(((WebhookRejectedException) e).status()).isEqualTo(401));
        assertThatThrownBy(() -> provider.read("partner", endpoint, Map.of(), body))
                .satisfies(e -> assertThat(((WebhookRejectedException) e).status()).isEqualTo(401));
    }

    @Test
    void aSignedEndpointWithAFixedTypeIgnoresTheTypeHeader() {
        // Only the body is signed: a captured request replayed with another CE-Type must not become another event.
        var endpoint = endpoint();
        endpoint.setSecret("s3cret");
        endpoint.setType("com.partner.order.changed");
        var headers = new HashMap<String, String>();
        headers.put("x-signature-256", Signatures.hmacSha256Hex("s3cret", body));
        headers.put("ce-type", "com.partner.order.cancelled");

        assertThat(provider.read("partner", endpoint, headers, body).type()).isEqualTo("com.partner.order.changed");

        // Unsigned, or signed without a fixed type, the header still says the type.
        var unsigned = endpoint();
        unsigned.setType("com.partner.order.changed");
        assertThat(provider.read("partner", unsigned, headers, body).type()).isEqualTo("com.partner.order.cancelled");
        var noFixedType = endpoint();
        noFixedType.setSecret("s3cret");
        assertThat(provider.read("partner", noFixedType, headers, body).type()).isEqualTo("com.partner.order.cancelled");
    }

    /**
     * The signature covers the body, so on a signed endpoint the body is what says which event this is. The id
     * used to come from {@code CE-Id}: a captured delivery sent again with another id, or with none (a random
     * one each time), was a new event to the engine every time.
     */
    @Test
    void onASignedEndpointAReplayedBodyIsTheSameEventWhateverItsHeadersSay() {
        var endpoint = endpoint();
        endpoint.setSecret("s3cret");
        endpoint.setType("com.partner.payment.captured");
        var signature = "sha256=" + Signatures.hmacSha256Hex("s3cret", body);

        var first = provider.read("partner", endpoint, Map.of("x-signature-256", signature, "ce-id", "evt-1"), body);
        var otherId = provider.read("partner", endpoint, Map.of("x-signature-256", signature, "ce-id", "evt-2"), body);
        var noId = provider.read("partner", endpoint, Map.of("x-signature-256", signature), body);

        assertThat(first.id()).isEqualTo(Signatures.sha256Hex(body));
        assertThat(otherId.id()).isEqualTo(first.id());
        assertThat(noId.id()).isEqualTo(first.id());
        assertThat(first.extensions()).containsEntry("deliveryid", "evt-1");
        assertThat(noId.extensions()).isEmpty();

        var otherBody = "{\"orderId\": \"O-2\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(provider.read("partner", endpoint, Map.of("x-signature-256",
                Signatures.hmacSha256Hex("s3cret", otherBody)), otherBody).id()).isNotEqualTo(first.id());
    }

    @Test
    void withASubjectPointerTheSubjectComesFromTheSignedBodyAndNotFromAHeader() {
        var endpoint = endpoint();
        endpoint.setSecret("s3cret");
        endpoint.setType("com.partner.order.changed");
        endpoint.setSubjectPointer("/orderId");
        var signature = Signatures.hmacSha256Hex("s3cret", body);

        var event = provider.read("partner", endpoint, Map.of("x-signature-256", signature, "ce-subject", "someone-elses-order"), body);
        assertThat(event.subject()).isEqualTo("O-1");
        assertThat(event.key()).isEqualTo("O-1");

        var without = "{\"other\": 1}".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> provider.read("partner", endpoint,
                Map.of("x-signature-256", Signatures.hmacSha256Hex("s3cret", without), "ce-subject", "x"), without))
                .isInstanceOfSatisfying(WebhookRejectedException.class, e -> assertThat(e.status()).isEqualTo(400));
        var notJson = "orderId=O-1".getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> provider.read("partner", endpoint,
                Map.of("x-signature-256", Signatures.hmacSha256Hex("s3cret", notJson)), notJson))
                .isInstanceOfSatisfying(WebhookRejectedException.class, e -> assertThat(e.status()).isEqualTo(400));
    }

    @Test
    void withATimestampHeaderTheTimestampIsSignedAndAStaleDeliveryIsRefused() {
        var now = java.time.Instant.parse("2026-12-19T10:00:00Z");
        var timed = new GenericWebhookProvider(java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));
        var endpoint = endpoint();
        endpoint.setSecret("s3cret");
        endpoint.setType("com.partner.payment.captured");
        endpoint.setTimestampHeader("X-Signature-Timestamp");

        var at = String.valueOf(now.minusSeconds(30).getEpochSecond());
        var signature = Signatures.hmacSha256Hex("s3cret", Signatures.timestamped(at, body));
        var event = timed.read("partner", endpoint, Map.of("x-signature-256", signature, "x-signature-timestamp", at), body);
        // The sender's retry — same time, same body — is the same event; the body signed again later is another.
        assertThat(timed.read("partner", endpoint, Map.of("x-signature-256", signature, "x-signature-timestamp", at,
                "ce-id", "other"), body).id()).isEqualTo(event.id());
        var later = String.valueOf(now.getEpochSecond());
        assertThat(timed.read("partner", endpoint, Map.of("x-signature-256",
                Signatures.hmacSha256Hex("s3cret", Signatures.timestamped(later, body)), "x-signature-timestamp", later), body).id())
                .isNotEqualTo(event.id());

        // The timestamp is covered: a captured delivery cannot be given a fresh one, and a body-only signature is not enough.
        assertThatThrownBy(() -> timed.read("partner", endpoint, Map.of("x-signature-256", signature, "x-signature-timestamp", later), body))
                .isInstanceOfSatisfying(WebhookRejectedException.class, e -> assertThat(e.status()).isEqualTo(401));
        assertThatThrownBy(() -> timed.read("partner", endpoint, Map.of("x-signature-256", Signatures.hmacSha256Hex("s3cret", body),
                "x-signature-timestamp", at), body))
                .isInstanceOfSatisfying(WebhookRejectedException.class, e -> assertThat(e.status()).isEqualTo(401));
        assertThatThrownBy(() -> timed.read("partner", endpoint, Map.of("x-signature-256", signature), body))
                .isInstanceOfSatisfying(WebhookRejectedException.class, e -> assertThat(e.status()).isEqualTo(401));
        assertThatThrownBy(() -> timed.read("partner", endpoint, Map.of("x-signature-256", signature, "x-signature-timestamp", "yesterday"), body))
                .isInstanceOfSatisfying(WebhookRejectedException.class, e -> assertThat(e.status()).isEqualTo(401));

        // Correctly signed, but older (or further ahead) than the endpoint accepts: five minutes by default.
        for (var stale : java.util.List.of(now.minusSeconds(301), now.plusSeconds(301))) {
            var then = String.valueOf(stale.getEpochSecond());
            var valid = Signatures.hmacSha256Hex("s3cret", Signatures.timestamped(then, body));
            assertThatThrownBy(() -> timed.read("partner", endpoint, Map.of("x-signature-256", valid, "x-signature-timestamp", then), body))
                    .isInstanceOfSatisfying(WebhookRejectedException.class, e -> {
                        assertThat(e.status()).isEqualTo(401);
                        assertThat(e.getMessage()).contains("timestamp-tolerance");
                    });
        }
        endpoint.setTimestampTolerance(java.time.Duration.ofMinutes(10));
        var then = String.valueOf(now.minusSeconds(301).getEpochSecond());
        assertThat(timed.read("partner", endpoint, Map.of("x-signature-256",
                Signatures.hmacSha256Hex("s3cret", Signatures.timestamped(then, body)), "x-signature-timestamp", then), body).id()).isNotBlank();
    }

    @Test
    void anUnsignedEndpointKeepsTheSendersIdAndSubject() {
        var endpoint = endpoint();
        endpoint.setType("t");
        var event = provider.read("partner", endpoint, Map.of("ce-id", "evt-9", "ce-subject", "O-9"), body);
        assertThat(event.id()).isEqualTo("evt-9");
        assertThat(event.subject()).isEqualTo("O-9");
        assertThat(event.extensions()).isEmpty();
    }

    @Test
    void aSignedEndpointWithoutASignatureHeaderNameChecksTheDefaultOneAndSaysWhich() {
        var endpoint = endpoint();
        endpoint.setSecret("s3cret");
        endpoint.setSignatureHeader(null);
        endpoint.setType("t");

        var signed = new HashMap<String, String>();
        signed.put("x-signature-256", Signatures.hmacSha256Hex("s3cret", body));
        assertThat(provider.read("partner", endpoint, signed, body).type()).isEqualTo("t");

        // The refusal names the header the sender has to set, not "null".
        assertThatThrownBy(() -> provider.read("partner", endpoint, Map.of(), body))
                .isInstanceOfSatisfying(WebhookRejectedException.class, e -> {
                    assertThat(e.status()).isEqualTo(401);
                    assertThat(e.getMessage()).containsIgnoringCase("x-signature-256").doesNotContain("null");
                });
    }

    @Test
    void withoutHeaderNamesOrBodyTheConfiguredTypeAndAFreshIdAreUsed() {
        var endpoint = endpoint();
        endpoint.setTypeHeader(null);
        endpoint.setIdHeader(" ");
        endpoint.setType("com.partner.ping");

        var event = provider.read("partner", endpoint, Map.of("ce-type", "ignored", "ce-id", "ignored"), null);

        assertThat(event.type()).isEqualTo("com.partner.ping");
        assertThat(event.id()).isNotEqualTo("ignored");
        assertThat(event.data()).isEmpty();
        assertThat(event.dataContentType()).isEqualTo("application/json");
    }

    @Test
    void aBlankHeaderValueIsNoValue() {
        var endpoint = endpoint();
        endpoint.setType("com.partner.ping");
        var event = provider.read("partner", endpoint, Map.of("ce-type", "  ", "ce-subject", " "), body);
        assertThat(event.type()).isEqualTo("com.partner.ping");
        assertThat(event.subject()).isNull();
    }
}
