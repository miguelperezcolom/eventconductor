package io.mateu.workflow.connectorgen;

/** The document cannot be read, or what was asked of it cannot be generated; the message says why. */
public class GenerationException extends RuntimeException {

    public GenerationException(String message) {
        super(message);
    }

    public GenerationException(String message, Throwable cause) {
        super(message, cause);
    }
}
