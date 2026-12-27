package io.mateu.workflow.crypto;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A value whose key is not configured says so, and is told from one that can never be opened. */
class MissingKeyTest {

    private final VariableEncryption former = encryption("former", 1);
    private final VariableEncryption current = encryption("current", 2);

    private static VariableEncryption encryption(String keyId, int fill) {
        var key = new byte[32];
        java.util.Arrays.fill(key, (byte) fill);
        return new VariableEncryption(new AesGcmVariableCodec(keyId, Map.of(keyId, key)));
    }

    @Test
    void theMissingKeyIsNamedAndFoundBehindOtherFailures() {
        var sealed = former.seal("4111");

        for (var without : new VariableEncryption[]{current, VariableEncryption.DISABLED}) {
            assertThatThrownBy(() -> without.open(sealed)).isInstanceOfSatisfying(UnknownEncryptionKeyException.class,
                    missing -> assertThat(missing.keyId()).isEqualTo("former"));
        }
        var missing = new UnknownEncryptionKeyException("former", "not configured");
        assertThat(UnknownEncryptionKeyException.behind(new IllegalStateException(new RuntimeException(missing)))).isSameAs(missing);
        assertThat(UnknownEncryptionKeyException.behind(new IllegalStateException("another"))).isNull();
        assertThat(UnknownEncryptionKeyException.behind(null)).isNull();
    }

    @Test
    void opensTellsWhatCanBeOpenedHere() {
        var sealed = current.seal("4111");

        assertThat(current.opens(sealed)).isTrue();
        assertThat(former.opens(sealed)).isFalse();
        assertThat(current.opens(sealed.substring(0, sealed.length() - 6) + "AAAAAA")).as("altered").isFalse();
    }

    @Test
    void aTextIsSealedWhateverItLooksLike() {
        var text = former.seal("4111");

        var sealed = current.sealText(text);

        assertThat(sealed).isNotEqualTo(text);
        assertThat(current.open(sealed)).isEqualTo(text);
    }

    @Test
    void theSealedTextsOfADocumentAreReplacedInPlace() throws Exception {
        var sealed = former.seal("4111");
        var json = new ObjectMapper();
        var document = json.readTree("""
                {"card": "%1$s", "name": "Ann", "list": ["%1$s", "x", {"card": "%1$s"}], "n": 1}""".formatted(sealed));

        assertThat(SensitivePayloads.replaceSealedLooking(document, text -> text)).isFalse();
        assertThat(SensitivePayloads.replaceSealedLooking(document, text -> "****")).isTrue();
        assertThat(document).isEqualTo(json.readTree("""
                {"card": "****", "name": "Ann", "list": ["****", "x", {"card": "****"}], "n": 1}"""));
    }

    @Test
    void theOptionIsOffUnlessSet() {
        var properties = new EncryptionProperties();
        assertThat(properties.isSealOutboxTopic()).isFalse();
        properties.setSealOutboxTopic(true);
        assertThat(properties.isSealOutboxTopic()).isTrue();
    }
}
