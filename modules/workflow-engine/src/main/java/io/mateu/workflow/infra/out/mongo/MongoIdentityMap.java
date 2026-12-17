package io.mateu.workflow.infra.out.mongo;

import org.bson.Document;

import java.lang.ref.WeakReference;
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

    private record Held<T>(String rev, WeakReference<T> instance) {
    }

    private final ConcurrentHashMap<String, Held<T>> held = new ConcurrentHashMap<>();

    /** Stamps {@code document} for a save of {@code instance}, and remembers the instance under that stamp. */
    void saving(String id, T instance, Document document) {
        var rev = UUID.randomUUID().toString();
        document.put(REV, rev);
        held.put(id, new Held<>(rev, new WeakReference<>(instance)));
    }

    /** The instance for {@code document}: the one held, when it is still current, else {@code reader}'s. */
    T read(Document document, Function<Document, T> reader) {
        var id = document.getString("_id");
        var rev = document.getString(REV);
        var current = held.get(id);
        if (current != null && rev != null && rev.equals(current.rev())) {
            var instance = current.instance().get();
            if (instance != null) {
                return instance;
            }
        }
        var instance = reader.apply(document);
        if (rev != null) {
            held.put(id, new Held<>(rev, new WeakReference<>(instance)));
        }
        return instance;
    }

    void forget(Iterable<String> ids) {
        ids.forEach(held::remove);
    }

    /** Drops entries whose instance was collected; cheap enough to run now and then. */
    void sweep() {
        held.values().removeIf(h -> h.instance().get() == null);
    }
}
