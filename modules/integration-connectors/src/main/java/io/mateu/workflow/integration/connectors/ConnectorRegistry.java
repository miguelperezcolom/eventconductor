package io.mateu.workflow.integration.connectors;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The connectors the engine knows, by id and version. Kept in memory: connectors are files, read again at
 * every start, and a definition keeps its expansion once imported — a running process never needs one.
 *
 * <p>The same {@code id@version} registered twice must be the same connector: two different files claiming one
 * version would make the expansion depend on load order, so the second is refused (and recorded as a failure).
 */
public class ConnectorRegistry {

    /** A file that could not be loaded, and why — shown wherever a step names its connector. */
    public record LoadFailure(String location, List<String> problems) {
    }

    private final Map<String, TreeMap<Integer, Connector>> byId = new ConcurrentHashMap<>();
    private final List<LoadFailure> failures = new CopyOnWriteArrayList<>();

    /** Registers {@code connector}; refuses a different connector under an {@code id@version} already taken. */
    public synchronized void register(Connector connector) {
        var versions = byId.computeIfAbsent(connector.id(), id -> new TreeMap<>());
        var existing = versions.get(connector.version());
        if (existing != null && !sameContent(existing, connector)) {
            throw new ConnectorException(connector.source(), List.of("connector " + connector.ref()
                    + " is already loaded from " + existing.source() + " with a different content: give this one"
                    + " a new version."));
        }
        if (existing == null) {
            versions.put(connector.version(), connector);
        }
    }

    void failed(String location, List<String> problems) {
        failures.add(new LoadFailure(location, problems));
    }

    public Optional<Connector> find(String id, int version) {
        var versions = byId.get(id);
        return versions == null ? Optional.empty() : Optional.ofNullable(versions.get(version));
    }

    public Optional<Connector> findLatest(String id) {
        var versions = byId.get(id);
        return versions == null || versions.isEmpty() ? Optional.empty() : Optional.of(versions.lastEntry().getValue());
    }

    /** Every connector, every version, by id then version. */
    public List<Connector> findAll() {
        var all = new ArrayList<Connector>();
        byId.values().forEach(versions -> all.addAll(versions.values()));
        all.sort(Comparator.comparing(Connector::id).thenComparing(Connector::version));
        return all;
    }

    /** The latest version of each connector, by id. */
    public List<Connector> latest() {
        return byId.values().stream().filter(versions -> !versions.isEmpty())
                .map(versions -> versions.lastEntry().getValue())
                .sorted(Comparator.comparing(Connector::id)).toList();
    }

    public List<LoadFailure> failures() {
        return List.copyOf(failures);
    }

    private static boolean sameContent(Connector a, Connector b) {
        return a.withSource(null).equals(b.withSource(null));
    }
}
