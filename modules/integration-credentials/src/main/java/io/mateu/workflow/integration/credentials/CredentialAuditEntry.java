package io.mateu.workflow.integration.credentials;

import java.time.Instant;

/**
 * One line of a credential's audit trail: created, rotated, updated, disabled, enabled, deleted,
 * delete-refused, use-denied. Never a value.
 */
public record CredentialAuditEntry(String id, String credentialName, String action, String actor, Instant at,
                                   String detail) {
}
