package io.mateu.workflow.integration.credentials;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** Where credentials and their audit trail are kept: memory (a laptop, tests) or the engine's database. */
public interface CredentialRepository {

    /** A credential and its sealed secrets. */
    record Stored(Credential credential, SealedSecrets secrets) {
    }

    Optional<Stored> find(String name);

    List<Credential> findAll();

    /** Inserts; false when the name is taken. */
    boolean insert(Stored stored);

    /** Replaces an existing one (description, hosts, settings, status, secrets). */
    void update(Stored stored);

    void delete(String name);

    void touch(String name, Instant usedAt);

    void audit(CredentialAuditEntry entry);

    List<CredentialAuditEntry> auditOf(String name, int limit);
}
