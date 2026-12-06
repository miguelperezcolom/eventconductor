package io.mateu.workflow.integration.credentials;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

/**
 * Envelope encryption of a credential's secrets: a fresh AES-256 data key per seal, the secrets' JSON
 * encrypted with it (AES-GCM, the credential's name as additional authenticated data), the data key wrapped
 * by the {@link CredentialKeyProvider}. Nothing here keeps a key or a value after it returns.
 */
public final class CredentialCipher {

    private static final int IV_BYTES = 12;
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CredentialKeyProvider keys;
    private final SecureRandom random = new SecureRandom();

    public CredentialCipher(CredentialKeyProvider keys) {
        this.keys = keys;
    }

    public SealedSecrets seal(String credentialName, Map<String, String> secrets) {
        var dataKey = new byte[32];
        random.nextBytes(dataKey);
        byte[] plain = null;
        try {
            plain = JSON.writeValueAsBytes(secrets);
            var iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            var cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(dataKey, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD(credentialName.getBytes(StandardCharsets.UTF_8));
            var sealed = cipher.doFinal(plain);
            var out = new byte[IV_BYTES + sealed.length];
            System.arraycopy(iv, 0, out, 0, IV_BYTES);
            System.arraycopy(sealed, 0, out, IV_BYTES, sealed.length);
            var keyId = keys.activeKeyId();
            return new SealedSecrets(keyId, Base64.getEncoder().encodeToString(keys.wrap(dataKey)),
                    Base64.getEncoder().encodeToString(out));
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw new IllegalStateException("Could not seal the secrets of credential '" + credentialName + "'", e);
        } finally {
            Arrays.fill(dataKey, (byte) 0);
            if (plain != null) {
                Arrays.fill(plain, (byte) 0);
            }
        }
    }

    public Map<String, String> open(String credentialName, SealedSecrets sealed) {
        byte[] dataKey = null;
        byte[] plain = null;
        try {
            dataKey = keys.unwrap(sealed.keyId(), Base64.getDecoder().decode(sealed.wrappedKey()));
            var bytes = Base64.getDecoder().decode(sealed.ciphertext());
            var cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(dataKey, "AES"), new GCMParameterSpec(128, bytes, 0, IV_BYTES));
            cipher.updateAAD(credentialName.getBytes(StandardCharsets.UTF_8));
            plain = cipher.doFinal(bytes, IV_BYTES, bytes.length - IV_BYTES);
            return JSON.readValue(plain, new TypeReference<Map<String, String>>() {
            });
        } catch (GeneralSecurityException | java.io.IOException | IllegalArgumentException e) {
            throw new CredentialException.Unreadable("The secrets of credential '" + credentialName
                    + "' cannot be opened (tampered with, moved from another credential, or sealed with another key)", e);
        } finally {
            if (dataKey != null) {
                Arrays.fill(dataKey, (byte) 0);
            }
            if (plain != null) {
                Arrays.fill(plain, (byte) 0);
            }
        }
    }
}
