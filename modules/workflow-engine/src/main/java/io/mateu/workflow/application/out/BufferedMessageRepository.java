package io.mateu.workflow.application.out;

import io.mateu.workflow.domain.aggregates.BufferedMessage;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The messages kept for {@code WAIT_FOR_MESSAGE} steps with a {@code buffer} that were not waiting yet when the
 * message arrived. In memory for {@code workflow.persistence=memory}, the {@code buffered_message} table for jpa,
 * the {@code ec_buffered_message} collection for mongo.
 */
public interface BufferedMessageRepository {

    /** Keeps a message. */
    void save(BufferedMessage message);

    /**
     * The newest message kept under {@code subscriptionKey} that arrived at or after {@code receivedAfter}, has not
     * expired at {@code now} and {@code mayTake} accepts, for the step execution {@code takerId}. It stays in the
     * store: taking it is {@link #claim}. One another step has claimed is not offered.
     */
    Optional<BufferedMessage> find(String takerId, String subscriptionKey, Instant receivedAfter, Instant now,
                                   Predicate<BufferedMessage> mayTake);

    /**
     * Takes a message for the step execution {@code takerId}; false when another step has it. Atomic: a message
     * completes one wait. Called while the step is being completed, and one with it: in its transaction where there is
     * one, so that a completion that is not committed leaves the message where it was; where there is none, the message
     * is only set aside for that step, until {@link #used} or {@link #release}, or until the node that did it is taken
     * for dead.
     */
    boolean claim(BufferedMessage message, String takerId);

    /** The step that claimed the message is stored as completed by it: it can be forgotten. */
    default void used(BufferedMessage message) {
    }

    /** The step that claimed the message was not completed by it after all: it is there for the next one again. */
    default void release(BufferedMessage message) {
    }

    /** The most recent messages kept first, at most {@code limit}; only one message name's when it is not null. */
    List<BufferedMessage> recent(int limit, String messageName);

    /** Forgets the messages that expired before {@code now}; how many. */
    int purgeExpired(Instant now);
}
