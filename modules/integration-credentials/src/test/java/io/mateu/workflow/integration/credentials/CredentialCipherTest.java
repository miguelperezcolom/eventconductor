package io.mateu.workflow.integration.credentials;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CredentialCipherTest {

    static final String KEY_A = Base64.getEncoder().encodeToString(new byte[32]);
    static final String KEY_B = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());

    @Test
    void sealsAndOpens() {
        var cipher = new CredentialCipher(MasterKeyCredentialKeyProvider.of(KEY_B));
        var sealed = cipher.seal("slack", Map.of("token", "xoxb-secret"));
        assertThat(sealed.ciphertext()).doesNotContain("xoxb");
        assertThat(sealed.toString()).doesNotContain("xoxb").doesNotContain(sealed.wrappedKey());
        assertThat(cipher.open("slack", sealed)).containsEntry("token", "xoxb-secret");
        // A fresh data key and IV each time.
        assertThat(cipher.seal("slack", Map.of("token", "xoxb-secret")).ciphertext()).isNotEqualTo(sealed.ciphertext());
    }

    @Test
    void aSealedValueOpensOnlyForItsOwnCredential() {
        var cipher = new CredentialCipher(MasterKeyCredentialKeyProvider.of(KEY_B));
        var sealed = cipher.seal("slack", Map.of("token", "t"));
        assertThatThrownBy(() -> cipher.open("github", sealed)).isInstanceOf(CredentialException.Unreadable.class);
        var tampered = new SealedSecrets(sealed.keyId(), sealed.wrappedKey(),
                Base64.getEncoder().encodeToString(flip(Base64.getDecoder().decode(sealed.ciphertext()))));
        assertThatThrownBy(() -> cipher.open("slack", tampered)).isInstanceOf(CredentialException.Unreadable.class);
    }

    @Test
    void rotationKeepsOldKeysReadable() {
        var old = new CredentialCipher(new MasterKeyCredentialKeyProvider("k1", Map.of("k1", KEY_A)));
        var sealed = old.seal("jira", Map.of("value", "v"));
        var rotated = new CredentialCipher(new MasterKeyCredentialKeyProvider("k2", Map.of("k1", KEY_A, "k2", KEY_B)));
        assertThat(rotated.open("jira", sealed)).containsEntry("value", "v");
        assertThat(rotated.seal("jira", Map.of("value", "v")).keyId()).isEqualTo("k2");
        var withoutOld = new CredentialCipher(new MasterKeyCredentialKeyProvider("k2", Map.of("k2", KEY_B)));
        assertThatThrownBy(() -> withoutOld.open("jira", sealed)).isInstanceOf(CredentialException.Unreadable.class)
                .hasMessageContaining("k1");
    }

    @Test
    void aMasterKeyMustBe32Bytes() {
        assertThatThrownBy(() -> MasterKeyCredentialKeyProvider.of(Base64.getEncoder().encodeToString(new byte[16])))
                .hasMessageContaining("32 bytes").hasMessageContaining("openssl rand -base64 32");
        assertThatThrownBy(() -> MasterKeyCredentialKeyProvider.of("not base64!")).hasMessageContaining("base64");
        assertThatThrownBy(() -> new MasterKeyCredentialKeyProvider(null, Map.of("a", KEY_A, "b", KEY_B)))
                .hasMessageContaining("active-key");
    }

    private static byte[] flip(byte[] bytes) {
        bytes[bytes.length - 1] ^= 1;
        return bytes;
    }
}
