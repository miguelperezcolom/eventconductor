package io.mateu.workflow.application.services;

/**
 * The rule reads a variable that is encrypted with a key this worker does not have. The message names the variable
 * and the key.
 */
public class SealedFactException extends RuntimeException {

    public SealedFactException(String variable, String keyId) {
        super("The rule reads '" + variable + "', which is encrypted with key '" + keyId + "', and this rules worker"
                + " does not have that key: configure workflow.encryption.keys." + keyId + " as in the engine");
    }
}
