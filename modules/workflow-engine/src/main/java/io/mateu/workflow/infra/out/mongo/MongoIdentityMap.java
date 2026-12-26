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
 *
 * <p>It also says over which revs an instance may be written ({@link #over}). A save replaces the whole document, so
 * one made from a document that another node has changed since would undo that change. Within this JVM the last save
 * wins, as in memory mode: its threads share the instance, and the process lock puts them in turns.
 */
final class MongoIdentityMap<T> {

    static final String REV = "rev";

    /**
     * @param recent  the revs this JVM wrote before {@code rev}, whose documents may still be read meanwhile
     * @param lineage the same object for as long as nobody else writes the document
     */
    private record Held<T>(String rev, List<String> recent, Object lineage, WeakReference<T> instance) {

        boolean knows(String documentRev) {
            return documentRev != null && (documentRev.equals(rev) || recent.contains(documentRev));
        }

        Held<T> withoutInstance() {
            return new Held<>(rev, recent, lineage, new WeakReference<>(null));
        }
    }

    /** What an instance was read or last saved as; its copies carry it. */
    record Stamp(String rev, Object lineage) {
    }

    private static final int RECENT = 8;

    private final ConcurrentHashMap<String, Held<T>> held = new ConcurrentHashMap<>();

    /** How an instance is told what it was read or saved as, and asked. */
    private final java.util.function.BiConsumer<T, Object> stamper;
    private final Function<T, Object> stampOf;

    MongoIdentityMap() {
        this((instance, stamp) -> { }, instance -> null);
    }

    MongoIdentityMap(java.util.function.BiConsumer<T, Object> stamper, Function<T, Object> stampOf) {
        this.stamper = stamper;
        this.stampOf = stampOf;
    }

    /**
     * The revs {@code instance} may be written over: the one it was read as, or any this JVM has written since on top
     * of that. Null when it was never read (a new one, or a document of a version that kept no rev): any.
     */
    java.util.Set<String> over(String id, T instance) {
        if (!(stampOf.apply(instance) instanceof Stamp stamp)) {
            return null;
        }
        var revs = new java.util.LinkedHashSet<String>();
        revs.add(stamp.rev());
        var current = held.get(id);
        if (current != null && current.lineage() == stamp.lineage()) {
            revs.add(current.rev());
            revs.addAll(current.recent());
        }
        return revs;
    }

    /** The one rev {@code instance} was read as: nobody, this JVM included, has written it since. Null as {@link #over}. */
    java.util.Set<String> unchanged(T instance) {
        return stampOf.apply(instance) instanceof Stamp stamp ? java.util.Set.of(stamp.rev()) : null;
    }

    /**
     * Stamps {@code document} for a save of {@code instance}, and remembers the instance under that stamp. What the
     * instance was stamped with before, to put back if the save fails.
     */
    Object saving(String id, T instance, Document document) {
        var rev = UUID.randomUUID().toString();
        document.put(REV, rev);
        held.compute(id, (key, previous) -> {
            var recent = new ArrayList<String>(RECENT);
            if (previous != null) {
                recent.add(previous.rev());
                previous.recent().stream().limit(RECENT - 1).forEach(recent::add);
            }
            var lineage = previous == null ? new Object() : previous.lineage();
            return new Held<>(rev, List.copyOf(recent), lineage, new WeakReference<>(instance));
        });
        var before = stampOf.apply(instance);
        stamper.accept(instance, new Stamp(rev, held.get(id) == null ? null : held.get(id).lineage()));
        return before;
    }

    /** A save that failed, or is not known to have been made: the next read takes what the database has. */
    void notSaved(String id, T instance, Object before) {
        stamper.accept(instance, before);
        forget(List.of(id));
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
            boolean own = current != null && current.knows(rev);
            var lineage = own ? current.lineage() : new Object();
            var fresh = new Held<>(rev, own ? current.recent() : List.<String>of(), lineage, new WeakReference<>(instance));
            stamper.accept(instance, new Stamp(rev, lineage));
            // Only over the entry this read looked at: a save that landed meanwhile keeps its own.
            held.compute(id, (key, now) -> now == current ? fresh : now);
        }
        return instance;
    }

    /** Forgets the instances, not who wrote the documents: an instance in hand may still be saved over its own saves. */
    void forget(Iterable<String> ids) {
        ids.forEach(id -> held.computeIfPresent(id, (key, h) -> h.withoutInstance()));
    }

    /** Forgets every instance {@code which} says: the next read of each takes what the database has. */
    void forgetIf(java.util.function.Predicate<T> which) {
        held.replaceAll((id, h) -> {
            var instance = h.instance().get();
            return instance != null && which.test(instance) ? h.withoutInstance() : h;
        });
    }

    /** Drops entries whose instance was collected; cheap enough to run now and then. */
    void sweep() {
        held.values().removeIf(h -> h.instance().get() == null);
    }
}
