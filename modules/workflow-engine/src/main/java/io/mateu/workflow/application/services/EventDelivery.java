package io.mateu.workflow.application.services;

import java.util.function.Consumer;

/**
 * The delivery of an event that is under way on this thread, seen by what it sets in motion and leaves for later.
 *
 * <p>A store that delivers its events on the saving thread (MongoDB) forgets an event once its handling returns. But
 * the dispatch of a task may return before its worker has run: a worker that answers inline dispatches the next step
 * from inside its answer, and that step's worker waits for the first one to return (see
 * {@code EmbeddedDownstreamEventPublisher}). Forgotten then, the task was only in this thread's memory, and a node that
 * died lost it. Whoever leaves something for later says so with {@link #postpone()}, and the event is not over until
 * that is done too.
 */
public final class EventDelivery {

    private static final ThreadLocal<EventDelivery> CURRENT = new ThreadLocal<>();

    private final Consumer<Boolean> outcome;
    /** The handling itself, and each thing left for later. */
    private int open = 1;
    private boolean again;

    private EventDelivery(Consumer<Boolean> outcome) {
        this.outcome = outcome;
    }

    /**
     * Runs {@code handling}, then tells {@code outcome} — now, or when the last thing it left for later is over —
     * whether the event is done (true) or has to be delivered again (false). Told nothing when {@code handling} throws.
     */
    public static void run(Runnable handling, Consumer<Boolean> outcome) {
        var enclosing = CURRENT.get();
        var delivery = new EventDelivery(outcome);
        CURRENT.set(delivery);
        try {
            handling.run();
        } finally {
            if (enclosing == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(enclosing);
            }
        }
        delivery.close(true);
    }

    /** Leaves part of the event being delivered on this thread for later; null when none is. */
    public static Postponed postpone() {
        var current = CURRENT.get();
        if (current == null) {
            return null;
        }
        synchronized (current) {
            current.open++;
        }
        return current::close;
    }

    /** Something an event left for later: to be told, once, when it is over. */
    @FunctionalInterface
    public interface Postponed {
        /** @param done false when the event has to be delivered again */
        void over(boolean done);
    }

    private void close(boolean done) {
        // What was left for later may end on another thread.
        boolean over;
        synchronized (this) {
            again |= !done;
            over = --open == 0;
        }
        if (over) {
            outcome.accept(!again);
        }
    }
}
