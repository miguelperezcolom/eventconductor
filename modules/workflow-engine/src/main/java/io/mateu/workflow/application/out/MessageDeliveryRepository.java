package io.mateu.workflow.application.out;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Which deliveries of a message were taken, and by which steps: what makes a message delivered again a duplicate
 * instead of an answer to the next wait for its name and key. In memory, the {@code message_delivery} table, or the
 * {@code ec_message_delivery} collection.
 */
public interface MessageDeliveryRepository {

    /** The step executions a delivery was for; empty when it has not been taken. */
    Optional<List<String>> takenBy(String deliveryKey);

    /**
     * Records who a delivery is for, in the caller's transaction when there is one.
     *
     * @throws ConcurrentProcessAccessException when somebody else recorded it first: whoever handles this copy tries
     *         again, and finds it taken
     */
    void take(String deliveryKey, List<String> stepExecutionIds, Instant now);

    /** Forgets who a delivery was for: they were not completed by it. */
    void forget(String deliveryKey);

    /** Forgets the deliveries taken before {@code cutoff}; returns how many. */
    int purgeTakenBefore(Instant cutoff);
}
