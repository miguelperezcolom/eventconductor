package io.mateu.workflow.crypto;

/**
 * A sealed value names a key this application does not have (now). Unlike the other reasons a value does not
 * open, this one goes away by itself: with the key configured again, the same value opens. So whoever holds
 * stored work that fails with it keeps the work and tries again later, instead of setting it aside as defective.
 */
public class UnknownEncryptionKeyException extends VariableDecryptionException {

    private static final int MAX_CAUSE_DEPTH = 20;

    private final String keyId;

    public UnknownEncryptionKeyException(String keyId, String message) {
        super(message);
        this.keyId = keyId;
    }

    /** The key that is missing. */
    public String keyId() {
        return keyId;
    }

    /** The missing key behind {@code failure}, or null when it failed for any other reason. */
    public static UnknownEncryptionKeyException behind(Throwable failure) {
        var depth = 0;
        for (var cause = failure; cause != null && depth++ < MAX_CAUSE_DEPTH; cause = cause.getCause()) {
            if (cause instanceof UnknownEncryptionKeyException unknown) {
                return unknown;
            }
        }
        return null;
    }
}
