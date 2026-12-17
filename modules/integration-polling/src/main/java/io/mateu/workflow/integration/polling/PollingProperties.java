package io.mateu.workflow.integration.polling;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/** {@code workflow.poll.*}: how polling triggers are run. */
@Data
@ConfigurationProperties(prefix = "workflow.poll")
public class PollingProperties {

    /** Run polling triggers at all; false leaves them inert (they stay valid in definitions). */
    private boolean enabled = true;

    /** How often the scheduler looks for due polls. */
    private Duration tick = Duration.ofSeconds(1);

    /** The most items one poll hands over; a trigger's {@code maxItems} may only lower it. */
    private int maxItems = 500;

    /**
     * How long a dispatched poll is waited for. Past it the run counts as failed (no HTTP worker answered — the
     * broker or the worker is down) and the trigger backs off; a reply arriving later is ignored.
     */
    private Duration replyTimeout = Duration.ofMinutes(2);

    /** Consecutive failures after which the trigger is reported as an incident (Failing on the Events page). */
    private int failureThreshold = 5;

    /** How many times {@code every} a failing trigger waits at most between runs (exponential back-off cap). */
    private int maxBackoffFactor = 8;

    /** Items not seen for this long are forgotten (a poll that returns one again later starts it again). */
    private Duration seenRetention = Duration.ofDays(30);

    /** The topic the {@code http-poll@1} task is dispatched on (kafka mode); the HTTP workers' topic. */
    private String topic = "http-calls";

    /** {@code auto} (the engine's store when it runs on jpa or mongo, else memory), {@code jdbc}, {@code mongo} or {@code memory}. */
    private String persistence = "auto";
}
