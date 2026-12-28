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

    /**
     * Runs {@code work} holding the credential's lock — across every engine node that shares this store — and
     * gives it the credential as it is once the lock is held. What {@code work} writes through this repository
     * is committed when it returns, on its own (never as part of a caller's transaction). This is how one node,
     * and only one, refreshes an OAuth2 token: providers that rotate refresh tokens invalidate the old one,
     * so two concurrent refreshes would leave one of them holding a dead token. Whoever changes a credential after
     * reading it does both in here too, or it could write the secrets it read over the ones a refresh has just stored.
     *
     * <p>The default serialises callers within this JVM only; a repository shared by several nodes must lock
     * across them (the JDBC one its row, {@code SELECT … FOR UPDATE} in a new transaction; the MongoDB one a lease).
     */
    default <T> T locked(String name, java.util.function.Function<Optional<Stored>, T> work) {
        synchronized (LocalLocks.of(this, name)) {
            return work.apply(find(name));
        }
    }

    /** The default {@link #locked}'s per-name monitors. */
    final class LocalLocks {
        private static final java.util.Map<Object, java.util.Map<String, Object>> LOCKS =
                java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

        static Object of(Object repository, String name) {
            return LOCKS.computeIfAbsent(repository, key -> new java.util.concurrent.ConcurrentHashMap<>())
                    .computeIfAbsent(name, key -> new Object());
        }

        private LocalLocks() {
        }
    }
}
