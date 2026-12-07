package io.mateu.workflow.integration.credentials;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Data keys wrapped with AES-256-GCM under a master key from configuration
 * ({@code workflow.credentials.master-key}, or several under {@code workflow.credentials.keys.<id>} with
 * {@code active-key} naming the one that wraps). Rotation: add a key, make it active, keep the old one until
 * every credential has been rotated (re-saved).
 */
public final class MasterKeyCredentialKeyProvider implements CredentialKeyProvider {

    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private final Map<String, SecretKeySpec> keys;
    private final String activeKeyId;
    private final SecureRandom random = new SecureRandom();

    /** One master key, base64, under the id {@code master}. */
    public static MasterKeyCredentialKeyProvider of(String base64Key) {
        return new MasterKeyCredentialKeyProvider("master", Map.of("master", base64Key));
    }

    /**
     * @param activeKeyId the key that wraps new data keys; may be null when exactly one key is given
     * @param base64Keys  key id → 32 bytes, base64
     */
    public MasterKeyCredentialKeyProvider(String activeKeyId, Map<String, String> base64Keys) {
        if (base64Keys == null || base64Keys.isEmpty()) {
            throw new IllegalArgumentException("No credential master key is configured.");
        }
        var built = new LinkedHashMap<String, SecretKeySpec>();
        base64Keys.forEach((id, encoded) -> {
            if (id == null || !id.matches("[A-Za-z0-9_-]{1,32}")) {
                throw new IllegalArgumentException("Credential key id '" + id + "' must be 1–32 letters, digits, '_' or '-'.");
            }
            byte[] material;
            try {
                material = Base64.getDecoder().decode(encoded == null ? "" : encoded.strip());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Credential key '" + id + "' is not base64.");
            }
            if (material.length != KEY_BYTES) {
                throw new IllegalArgumentException("Credential key '" + id + "' must be " + KEY_BYTES
                        + " bytes (AES-256), base64-encoded; it is " + material.length + " bytes."
                        + " Generate one with: openssl rand -base64 32");
            }
            built.put(id, new SecretKeySpec(material, "AES"));
        });
        if (activeKeyId == null || activeKeyId.isBlank()) {
            if (built.size() != 1) {
                throw new IllegalArgumentException("Several credential keys are configured (" + String.join(", ", built.keySet())
                        + "): set workflow.credentials.active-key to the one that wraps.");
            }
            activeKeyId = built.keySet().iterator().next();
        }
        if (!built.containsKey(activeKeyId)) {
            throw new IllegalArgumentException("workflow.credentials.active-key '" + activeKeyId
                    + "' is not one of the configured keys (" + String.join(", ", built.keySet()) + ").");
        }
        this.keys = Map.copyOf(built);
        this.activeKeyId = activeKeyId;
    }

    @Override
    public String activeKeyId() {
        return activeKeyId;
    }

    @Override
    public byte[] wrap(byte[] dataKey) {
        try {
            var iv = new byte[IV_BYTES];
            random.nextBytes(iv);
            var cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(activeKeyId), new GCMParameterSpec(128, iv));
            cipher.updateAAD(activeKeyId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sealed = cipher.doFinal(dataKey);
            var out = new byte[IV_BYTES + sealed.length];
            System.arraycopy(iv, 0, out, 0, IV_BYTES);
            System.arraycopy(sealed, 0, out, IV_BYTES, sealed.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not wrap a credential data key", e);
        }
    }

    @Override
    public byte[] unwrap(String keyId, byte[] wrapped) {
        var key = keys.get(keyId);
        if (key == null) {
            throw new CredentialException.Unreadable("Credential key '" + keyId + "' is not configured: a credential"
                    + " sealed with it cannot be opened (keep old keys under workflow.credentials.keys until every"
                    + " credential has been rotated).", null);
        }
        try {
            var cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, wrapped, 0, IV_BYTES));
            cipher.updateAAD(keyId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return cipher.doFinal(wrapped, IV_BYTES, wrapped.length - IV_BYTES);
        } catch (GeneralSecurityException e) {
            throw new CredentialException.Unreadable("A credential data key does not open with key '" + keyId
                    + "' (a different key under the same id?)", e);
        }
    }
}
