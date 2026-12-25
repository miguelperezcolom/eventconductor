package io.mateu.workflow.infra.out.mongo;

import org.bson.Document;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * Gives every caller in this JVM the same instance of an aggregate for as long as it is unchanged in the
 * database — memory mode's semantics, which the engine's synchronous dispatch is written against: an event
 * handled in the middle of a save changes the very process the saving code holds, instead of a copy the
 * saving code would later write back over the handler's change.
 *
 * <p>Each save stamps the document with a new {@code rev}. A read whose document still carries the rev of
 * the instance held here returns that instance; a document another node (or a restart) changed is read
 * afresh. Instances are held weakly: one nobody references any more is simply read again next time, so the
 * map never grows the heap the way memory mode does.
 */
final class MongoIdentityMap<T> {

    static final String REV = "rev";

    /** {@code recent}: the revs this JVM wrote before {@code rev}, whose documents may still be read meanwhile. */
    private record Held<T>(String rev, List<String> recent, WeakReference<T> instance) {

        boolean knows(String documentRev) {
            return documentRev != null && (documentRev.equals(rev) || recent.contains(documentRev));
        }
    }

    private static final int RECENT = 8;

    private final ConcurrentHashMap<String, Held<T>> held = new ConcurrentHashMap<>();

    /** Stamps {@code document} for a save of {@code instance}, and remembers the instance under that stamp. */
    void saving(String id, T instance, Document document) {
        var rev = UUID.randomUUID().toString();
        document.put(REV, rev);
        held.compute(id, (key, previous) -> {
            var recent = new ArrayList<String>(RECENT);
            if (previous != null) {
                recent.add(previous.rev());
                previous.recent().stream().limit(RECENT - 1).forEach(recent::add);
            }
            return new Held<>(rev, List.copyOf(recent), new WeakReference<>(instance));
        });
    }

    /**
     * The instance for {@code document}: the one held when the document is at its rev — or at a rev this JVM
     * wrote before it, a read that overtook a save still on its way, which must not hand out a stale copy nor
     * forget the newer instance — else {@code reader}'s.
     */
    T read(Document document, Function<Document, T> reader) {
        var id = document.getString("_id");
        var rev = document.getString(REV);
        var current = held.get(id);
        if (current != null && current.knows(rev)) {
            var instance = current.instance().get();
            if (instance != null) {
                return instance;
            }
        }
        var instance = reader.apply(document);
        if (rev != null) {
            var fresh = new Held<>(rev, List.<String>of(), new WeakReference<>(instance));
            // Only over the entry this read looked at: a save that landed meanwhile keeps its own.
            held.compute(id, (key, now) -> now == current ? fresh : now);
        }
        return instance;
    }

    void forget(Iterable<String> ids) {
        ids.forEach(held::remove);
    }

    /** Forgets every instance {@code which} says: the next read of each takes what the database has. */
    void forgetIf(java.util.function.Predicate<T> which) {
        held.values().removeIf(h -> {
            var instance = h.instance().get();
            return instance == null || which.test(instance);
        });
    }

    /** Drops entries whose instance was collected; cheap enough to run now and then. */
    void sweep() {
        held.values().removeIf(h -> h.instance().get() == null);
    }
}
