package io.mateu.workflow.integration.credentials;

/**
 * Wraps and unwraps the data keys credentials are encrypted with. The default
 * ({@link MasterKeyCredentialKeyProvider}) uses a master key from configuration; a Vault Transit or cloud
 * KMS adapter implements this port so the master key never enters the process.
 */
public interface CredentialKeyProvider {

    /** The id of the key new data keys are wrapped with. */
    String activeKeyId();

    /** {@code dataKey} wrapped with the active key. */
    byte[] wrap(byte[] dataKey);

    /** A data key wrapped with key {@code keyId} — the active one or an older one still configured. */
    byte[] unwrap(String keyId, byte[] wrapped);
}
