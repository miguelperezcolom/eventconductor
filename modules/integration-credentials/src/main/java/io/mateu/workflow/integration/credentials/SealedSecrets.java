package io.mateu.workflow.integration.credentials;

/**
 * A credential's secrets as stored: AES-256-GCM ciphertext under a fresh data key, the data key wrapped by
 * the key provider's key {@code keyId}. The credential's name is authenticated with the ciphertext, so a
 * sealed value moved to another row does not open.
 *
 * @param keyId      the wrapping key's id (rotation: old ids stay readable while configured)
 * @param wrappedKey the data key, wrapped (base64)
 * @param ciphertext {@code iv ‖ ciphertext ‖ tag} of the secrets' JSON (base64)
 */
public record SealedSecrets(String keyId, String wrappedKey, String ciphertext) {

    @Override
    public String toString() {
        return "SealedSecrets[" + keyId + "]";
    }
}
