package io.mateu.workflow.kafka;

import org.springframework.messaging.MessageDeliveryException;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;

/**
 * Sends to the topics that definitions and configuration name: a step's {@code topic}, an event destination's. One of
 * them can be missing, where only the administrators create topics, or closed to this application, and that must
 * not hold back what goes anywhere else.
 *
 * <p>Two things it does about it:
 * <ul>
 *   <li><b>It asks for a topic before the first send to it</b>, unless the binder creates topics. The binder asks too,
 *       but for up to a minute and under a lock that every send of the application waits for.</li>
 *   <li><b>It tells a topic that is not there from a broker that is not there.</b> When the brokers themselves say that
 *       the topic does not exist, or that this application may not write to it, and still say so after a grace, the
 *       send fails with {@link PermanentSendFailures.UnreachableTopicException}, which is final. Before that, and
 *       when nobody answers, it fails like any send that is to be tried again.</li>
 * </ul>
 *
 * <p>The grace is for a topic (or an ACL) created a moment ago that not every broker knows of yet. Once it is over, the
 * answer holds for {@link #ASK_AGAIN} without asking.
 */
public class TopicReach implements AutoCloseable {

    /** How long a refusal is taken as said, with no question or send in between. */
    static final Duration ASK_AGAIN = Duration.ofSeconds(10);
    /** A topic nobody has been refused for this long starts its grace anew. */
    static final Duration FORGET = Duration.ofMinutes(10);

    /** Asks the brokers for a topic: why it cannot be used, or null (it can, or they do not say). */
    public interface Probe extends Function<String, String>, AutoCloseable {
        @Override
        default void close() {
        }
    }

    private record Refusal(long since, long last, String reason) {
    }

    private final Probe probe;
    private final UnaryOperator<String> topicOfBinding;
    private final long graceNanos;
    private final LongSupplier clock;
    private final Set<String> reached = ConcurrentHashMap.newKeySet();
    private final Map<String, Refusal> refusals = new ConcurrentHashMap<>();

    /**
     * @param probe null when the binder creates the topics it is asked for: there is nothing to ask
     */
    public TopicReach(Probe probe, UnaryOperator<String> topicOfBinding, Duration grace) {
        this(probe, topicOfBinding, grace, System::nanoTime);
    }

    TopicReach(Probe probe, UnaryOperator<String> topicOfBinding, Duration grace, LongSupplier clock) {
        this.probe = probe;
        this.topicOfBinding = topicOfBinding;
        this.graceNanos = grace.toNanos();
        this.clock = clock;
    }

    /** Through {@code reach} when there is one; just the send when there is none (hand-built senders). */
    public static void send(TopicReach reach, String binding, Runnable send) {
        if (reach == null) {
            send.run();
        } else {
            reach.send(binding, send);
        }
    }

    /** As {@link #send(TopicReach, String, Runnable)}, waiting out the grace here: for a caller nobody would call again. */
    public static void sendWaiting(TopicReach reach, String binding, Runnable send) {
        while (true) {
            try {
                send(reach, binding, send);
                return;
            } catch (NotYetException e) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** Runs {@code send}, a send to {@code binding}'s topic, if the topic can be reached. */
    public void send(String binding, Runnable send) {
        var topic = topicOfBinding.apply(binding);
        var refused = refusals.get(topic);
        if (refused != null && isFinal(refused) && clock.getAsLong() - refused.last() < ASK_AGAIN.toNanos()) {
            throw new PermanentSendFailures.UnreachableTopicException(topic, refused.reason(), null);
        }
        if (probe != null && !reached.contains(topic)) {
            var reason = probe.apply(topic);
            if (reason != null) {
                throw refused(topic, reason, null);
            }
        }
        try {
            send.run();
        } catch (RuntimeException e) {
            // Asked for again before the next one: it may have been deleted.
            reached.remove(topic);
            if (isAuthorization(e)) {
                throw refused(topic, "this application is not authorized to write to it", e);
            }
            if (refused != null && hasNoProducer(e)) {
                // Refused when its producer was made: until the binder makes it, a send says only that there is none.
                throw refused(topic, refused.reason(), e);
            }
            throw e;
        }
        reached.add(topic);
        refusals.remove(topic);
    }

    private boolean isFinal(Refusal refusal) {
        return refusal.last() - refusal.since() >= graceNanos;
    }

    private RuntimeException refused(String topic, String reason, RuntimeException cause) {
        var now = clock.getAsLong();
        var refusal = refusals.compute(topic, (t, before) -> new Refusal(
                before == null || now - before.last() > FORGET.toNanos() ? now : before.since(), now, reason));
        if (isFinal(refusal)) {
            return new PermanentSendFailures.UnreachableTopicException(topic, reason, cause);
        }
        // The cause is told, not chained: whoever asks whether this is final must not find it there.
        return new NotYetException("Topic '" + topic + "': " + reason + "; asking again in case it was just created"
                + (cause == null ? "" : " (" + cause + ")"));
    }

    /** Refused, but not for long enough to be final: to be tried again, as any send the brokers did not take. */
    public static class NotYetException extends MessageDeliveryException {
        NotYetException(String description) {
            super(description);
        }
    }

    private static boolean isAuthorization(Throwable failure) {
        return has(failure, "org.apache.kafka.common.errors.TopicAuthorizationException");
    }

    private static boolean hasNoProducer(Throwable failure) {
        return has(failure, "org.springframework.integration.MessageDispatchingException");
    }

    /** By name: neither is a dependency of every application that has this module. */
    private static boolean has(Throwable failure, String type) {
        var depth = 0;
        for (var cause = failure; cause != null && depth++ < 20; cause = cause.getCause()) {
            if (cause.getClass().getName().equals(type)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void close() throws Exception {
        if (probe != null) {
            probe.close();
        }
    }
}
