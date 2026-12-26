package io.mateu.workflow.security.signing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** guides/publishing-events: {@code ecauth} is a signature over the event's attributes and data: changed data is not believed. */
class EventSignatureWholeDataTest {

    @AfterEach
    void uninstall() {
        ProducerSigning.install(null);
    }

    private boolean verifies(String signedData, String deliveredData) {
        var keys = SigningKeys.generated();
        ProducerSigning.install(new ProducerSigning(keys, "ec", "ec", Duration.ofMinutes(5), true));
        var signature = EventAuthContext.sign(event(signedData), EventAuthContext.initiatorOf("user", "ana"));
        return new EnvelopeVerifier("ec", List.of(new EnvelopeVerifier.Producer("ec", keys::publicJwks, true)), null, null, null)
                .verify(signature, event(deliveredData), "d1").valid();
    }

    private static java.util.Map<String, Object> event(String data) {
        return EventAuthContext.signed("e1", "ec", "order.paid", "A-1", "user", "ana", data);
    }

    @Test
    void controlTheSameDataVerifiesAndAChangedTextOrObjectDoesNot() {
        assertThat(verifies("paid 100 to Alba", "paid 100 to Alba")).isTrue();
        assertThat(verifies("paid 100 to Alba", "paid 100 to Eve")).isFalse();
        assertThat(verifies("{\"to\":\"Alba\"}", "{\"to\":\"Eve\"}")).isFalse();
    }

    /** Signer and verifier of different versions keep understanding each other: one JSON value is signed as before. */
    @Test
    void dataThatIsOneJsonValueIsSignedAsAValue() {
        assertThat(event(" {\"to\": \"Alba\"}\n").get("data")).isInstanceOf(com.fasterxml.jackson.databind.JsonNode.class)
                .isEqualTo(event("{\"to\":\"Alba\"}").get("data"));
        assertThat(event("100 EUR to Alba").get("data")).isEqualTo("100 EUR to Alba");
    }

    @Test
    void aTextThatStartsWithANumberCannotBeChanged() {
        assertThat(verifies("100 EUR to Alba", "100 EUR to Eve")).isFalse();
    }

    @Test
    void aLineCannotBeAddedToJsonLines() {
        assertThat(verifies("{\"to\":\"Alba\"}", "{\"to\":\"Alba\"}\n{\"to\":\"Eve\"}")).isFalse();
    }
}
