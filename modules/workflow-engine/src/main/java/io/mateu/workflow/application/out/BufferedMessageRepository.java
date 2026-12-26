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
     * expired at {@code now} and {@code mayTake} accepts, removed from the store — atomically: two callers never take
     * the same one. A message {@code mayTake} refuses is not touched: it stays for whoever may take it.
     */
    Optional<BufferedMessage> take(String subscriptionKey, Instant receivedAfter, Instant now,
                                   Predicate<BufferedMessage> mayTake);

    /** The most recent messages kept first, at most {@code limit}; only one message name's when it is not null. */
    List<BufferedMessage> recent(int limit, String messageName);

    /** Forgets the messages that expired before {@code now}; how many. */
    int purgeExpired(Instant now);
}
