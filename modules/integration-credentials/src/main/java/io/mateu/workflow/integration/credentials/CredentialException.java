package io.mateu.workflow.integration.credentials;

/** Why a credential operation was refused; the subtype says how an API answers it. */
public abstract class CredentialException extends RuntimeException {

    protected CredentialException(String message) {
        super(message);
    }

    protected CredentialException(String message, Throwable cause) {
        super(message, cause);
    }

    /** No such credential (404). */
    public static final class NotFound extends CredentialException {
        public NotFound(String name) {
            super("No credential named '" + name + "'.");
        }

        private NotFound(String message, boolean ignored) {
            super(message);
        }

        /** No such OAuth2 app. */
        public static NotFound app(String name) {
            return new NotFound("No OAuth2 app named '" + name + "'.", true);
        }
    }

    /** The request is malformed (400). */
    public static final class Invalid extends CredentialException {
        public Invalid(String message) {
            super(message);
        }
    }

    /** It conflicts with the store's state: a name taken, a credential in use (409). */
    public static final class Conflict extends CredentialException {
        public Conflict(String message) {
            super(message);
        }
    }

    /** The store is switched off: no master key (503). */
    public static final class StoreDisabled extends CredentialException {
        public StoreDisabled() {
            super("The credential store is disabled: set workflow.credentials.master-key (32 random bytes, base64)"
                    + " to enable it. Credentials are never stored in clear.");
        }
    }

    /** A stored value could not be opened: the wrong or a missing key (500). */
    public static final class Unreadable extends CredentialException {
        public Unreadable(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
