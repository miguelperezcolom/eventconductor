package io.mateu.workflow.infra.out.mongo;

import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.Date;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Mutual exclusion by name across the threads of this node and the nodes sharing the database: a reentrant
 * lock locally and, held by the outermost hold only, a lease document in {@code collection} naming its holder
 * until a deadline. A node that dies holding a name loses it when the lease runs out. MongoDB's single-
 * document atomicity is all it needs: the upsert either matches an expired lease, creates the document, or
 * hits the unique {@code _id} of a live one.
 *
 * <p>The lease is how long a node that died is waited for, not how long an action may take: while the action runs
 * its lease is prolonged every third of it. A lease that could not be given back (the database went away) is given
 * back as soon as it answers, and does not stand in this node's way meanwhile.
 */
@Slf4j
public final class MongoMutex {

    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    private final String owner = UUID.randomUUID().toString();
    private final MongoTemplate mongo;
    private final String collection;
    private final long leaseMillis;

    public MongoMutex(MongoTemplate mongo, String collection, long leaseMillis) {
        this.mongo = mongo;
        this.collection = collection;
        this.leaseMillis = leaseMillis;
    }

    /** The result of a hold; {@code value} may be null. */
    public record Held<T>(T value) {
    }

    /** Runs {@code action} holding {@code name}; null when it could not be had within {@code timeout}. */
    public <T> Held<T> tryWith(String name, long timeout, TimeUnit unit, Supplier<T> action) {
        var lock = locks.computeIfAbsent(name, key -> new ReentrantLock());
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        try {
            if (!lock.tryLock(timeout, unit)) {
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        boolean outermost = lock.getHoldCount() == 1;
        try {
            if (!outermost) {
                return new Held<>(action.get());
            }
            boolean leased;
            try {
                leased = lease(name, deadline);
            } catch (RuntimeException e) {
                // It may have been taken all the same, the answer lost on its way.
                MongoLeases.releaseLater(leaseMillis, name, () -> giveBackLate(name));
                throw e;
            }
            if (!leased) {
                return null;
            }
            var renewal = MongoLeases.renewing(leaseMillis, name, () -> renew(name));
            try {
                return new Held<>(action.get());
            } finally {
                renewal.cancel(false);
                giveBack(name);
            }
        } finally {
            lock.unlock();
        }
    }

    /** Runs {@code action} holding {@code name}, waiting as long as it takes. */
    public <T> T with(String name, Supplier<T> action) {
        while (true) {
            var held = tryWith(name, 30, TimeUnit.SECONDS, action);
            if (held != null) {
                return held.value();
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new IllegalStateException("Interrupted waiting for " + name);
            }
        }
    }

    private void renew(String name) {
        var renewed = mongo.getCollection(collection).updateOne(new Document("_id", name).append("owner", owner),
                new Document("$set", new Document("until", new Date(System.currentTimeMillis() + leaseMillis))));
        if (renewed.getMatchedCount() == 0) {
            log.warn("The lease on {} in {} ran out while it was held: another node may have it", name, collection);
        }
    }

    /**
     * Gives the lease back. What the action did is done whatever becomes of this, so a failure is not the caller's:
     * the lease is given back later.
     */
    private void giveBack(String name) {
        try {
            release(name);
        } catch (RuntimeException e) {
            log.warn("Could not give back the lease on {} in {}; will try again: {}", name, collection, e.toString());
            MongoLeases.releaseLater(leaseMillis, name, () -> giveBackLate(name));
        }
    }

    private void release(String name) {
        mongo.getCollection(collection).deleteOne(new Document("_id", name).append("owner", owner));
    }

    private void giveBackLate(String name) {
        var lock = locks.computeIfAbsent(name, key -> new ReentrantLock());
        if (!lock.tryLock()) {
            return; // held here again, by an action that gives it back when it ends
        }
        try {
            release(name);
        } finally {
            lock.unlock();
        }
    }

    private boolean lease(String name, long deadline) {
        var documents = mongo.getCollection(collection);
        long backoff = 2;
        while (true) {
            var now = new Date();
            try {
                var taken = documents.updateOne(
                        // Run out, or this node's own: one it could not give back. Its threads take turns by the
                        // local lock, so none of them is using it.
                        new Document("_id", name).append("$or", java.util.List.of(
                                new Document("until", new Document("$lte", now)), new Document("owner", owner))),
                        new Document("$set", new Document("owner", owner).append("until", new Date(now.getTime() + leaseMillis))),
                        new com.mongodb.client.model.UpdateOptions().upsert(true));
                if (taken.getMatchedCount() > 0 || taken.getUpsertedId() != null) {
                    return true;
                }
            } catch (com.mongodb.MongoWriteException heldElsewhere) {
                // a live lease of another node
            }
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            backoff = Math.min(backoff * 2, 50);
        }
    }
}
