package io.mateu.workflow.integration.credentials;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A credential's description — everything about it but its secrets, which travel sealed
 * ({@link SealedSecrets}) and are never part of this record. Safe to list, log and return over REST.
 *
 * @param name        how definitions name it: {@code auth: { credential: <name> }}
 * @param hosts       where it may be sent (exact names or {@code *.suffix}); never empty
 * @param settings    the type's non-secret fields (an API key's header name, a token endpoint)
 * @param lastUsedAt  when a step last used it (updated at most once a minute)
 */
public record Credential(String name, CredentialType type, String description, List<String> hosts,
                         Map<String, String> settings, CredentialStatus status, String statusReason,
                         Instant createdAt, String createdBy, Instant updatedAt, String updatedBy, Instant lastUsedAt) {

    public Credential {
        hosts = hosts == null ? List.of() : List.copyOf(hosts);
        settings = settings == null ? Map.of() : Map.copyOf(settings);
        status = status == null ? CredentialStatus.ACTIVE : status;
    }

    Credential withStatus(CredentialStatus status, String reason, Instant at, String actor) {
        return new Credential(name, type, description, hosts, settings, status, reason, createdAt, createdBy, at, actor, lastUsedAt);
    }

    Credential withLastUsedAt(Instant at) {
        return new Credential(name, type, description, hosts, settings, status, statusReason, createdAt, createdBy,
                updatedAt, updatedBy, at);
    }
}
