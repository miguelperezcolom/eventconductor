package io.mateu.workflow.kafka;

/**
 * Tells a record the broker will never take from a broker that is away.
 *
 * <p>Everything that publishes here retries a refused send without limit, which is right for an outage and
 * wrong for a record that is refused for what it is: larger than the producer or the topic allows, or
 * addressed to a name Kafka does not accept, or to a topic named by a definition that is not there
 * ({@link TopicReach}; a broker that refuses one of the engine's own topics is not in that case). Retrying one of those holds back whatever waits behind it.
 */
public final class PermanentSendFailures {

    /** Bounded: cause chains are shallow, and cycles are real. */
    private static final int MAX_CAUSE_DEPTH = 20;

    private PermanentSendFailures() {
    }

    /** Whether {@code failure}, or anything that caused it, is a refusal of the record itself. */
    public static boolean isPermanent(Throwable failure) {
        return reason(failure) != null;
    }

    /** What the broker (or the producer, on its behalf) said when it refused the record; null when it is not permanent. */
    public static String reason(Throwable failure) {
        var depth = 0;
        for (var cause = failure; cause != null && depth++ < MAX_CAUSE_DEPTH; cause = cause.getCause()) {
            // By name: kafka-clients is optional in this module.
            switch (cause.getClass().getName()) {
                case "org.apache.kafka.common.errors.RecordTooLargeException",
                     "org.apache.kafka.common.errors.InvalidTopicException" -> {
                    return cause.getClass().getSimpleName() + ": " + cause.getMessage();
                }
                default -> { }
            }
            if (cause instanceof InvalidDestinationException || cause instanceof UnreachableTopicException) {
                return cause.getMessage();
            }
        }
        return null;
    }

    /** Whether Kafka accepts {@code topic} as a topic's name. */
    public static boolean isTopicName(String topic) {
        return topic != null && !topic.equals(".") && !topic.equals("..") && topic.length() <= 249
                && topic.matches("[a-zA-Z0-9._-]+");
    }

    /** A topic the brokers say is not there, or not for this application, after having been given time ({@link TopicReach}). */
    public static class UnreachableTopicException extends RuntimeException {
        public UnreachableTopicException(String topic, String reason, Throwable cause) {
            super("Topic '" + topic + "' cannot be written to: " + reason, cause);
        }
    }

    /** A message addressed to a name no topic can have. */
    public static class InvalidDestinationException extends RuntimeException {
        public InvalidDestinationException(String topic) {
            super("'" + topic + "' is not a Kafka topic name (letters, digits, '.', '_' and '-', at most 249 characters)");
        }
    }
}
