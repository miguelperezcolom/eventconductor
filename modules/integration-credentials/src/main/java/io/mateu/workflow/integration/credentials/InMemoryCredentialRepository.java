package io.mateu.workflow.integration.credentials;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Credentials in the heap: gone with the process. For a laptop and tests; the secrets are still sealed. */
public final class InMemoryCredentialRepository implements CredentialRepository {

    private final Map<String, Stored> credentials = new ConcurrentHashMap<>();
    private final List<CredentialAuditEntry> audit = new CopyOnWriteArrayList<>();

    @Override
    public Optional<Stored> find(String name) {
        return Optional.ofNullable(credentials.get(name));
    }

    @Override
    public List<Credential> findAll() {
        return credentials.values().stream().map(Stored::credential)
                .sorted(Comparator.comparing(Credential::name)).toList();
    }

    @Override
    public boolean insert(Stored stored) {
        return credentials.putIfAbsent(stored.credential().name(), stored) == null;
    }

    @Override
    public void update(Stored stored) {
        credentials.put(stored.credential().name(), stored);
    }

    @Override
    public void delete(String name) {
        credentials.remove(name);
    }

    @Override
    public void touch(String name, Instant usedAt) {
        credentials.computeIfPresent(name, (key, stored) ->
                new Stored(stored.credential().withLastUsedAt(usedAt), stored.secrets()));
    }

    @Override
    public void audit(CredentialAuditEntry entry) {
        audit.add(entry);
    }

    @Override
    public List<CredentialAuditEntry> auditOf(String name, int limit) {
        var mine = new ArrayList<>(audit.stream().filter(entry -> entry.credentialName().equals(name)).toList());
        mine.sort(Comparator.comparing(CredentialAuditEntry::at).reversed());
        return mine.subList(0, Math.min(limit, mine.size()));
    }
}
