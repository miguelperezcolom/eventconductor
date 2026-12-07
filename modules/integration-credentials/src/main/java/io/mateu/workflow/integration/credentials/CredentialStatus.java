package io.mateu.workflow.integration.credentials;

/** Whether a credential can be used. */
public enum CredentialStatus {
    /** Usable. */
    ACTIVE,
    /** Switched off by an operator: steps that name it fail, without retrying. */
    DISABLED,
    /** Its authorisation was lost (a refresh failed): a person has to re-authorise it. */
    NEEDS_REAUTH
}
