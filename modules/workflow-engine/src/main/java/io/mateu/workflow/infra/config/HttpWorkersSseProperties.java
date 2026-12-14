package io.mateu.workflow.infra.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Task streams over Server-Sent Events (2.50): {@code GET /workflow/api/workers/stream} pushes the tasks
 * leased to a worker instead of making it long-poll. Part of the HTTP worker API, so it is only there when
 * {@code workflow.workers.http.enabled=true}; leasing, leases and credentials are the API's.
 *
 * <pre>
 *   workflow:
 *     workers:
 *       http:
 *         sse:
 *           enabled: true        # default
 *           keepalive: 15s       # a ping on an idle stream, so proxies do not cut it
 *           max-streams: 100     # per node; past it a new stream gets a 429
 *           max-duration: 30m    # then the engine ends the stream and the worker reconnects (rebalancing)
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.workers.http.sse")
@Getter
@Setter
public class HttpWorkersSseProperties {

    /** Whether workers may open task streams. On by default when the HTTP worker API is. */
    private boolean enabled = true;

    /** How often an idle stream sends {@code event: ping}; keep it under every proxy's idle timeout. */
    private Duration keepalive = Duration.ofSeconds(15);

    /**
     * How many streams may be open on this node at once; past it a new stream gets a 429. A stream waiting
     * for tasks also holds one of {@code workflow.workers.http.max-waiting}, like a long-poll.
     */
    private int maxStreams = 100;

    /**
     * How long a stream lives before the engine ends it; the worker reconnects (possibly to another node),
     * so connections rebalance after a scale-out. Zero or negative: never.
     */
    private Duration maxDuration = Duration.ofMinutes(30);

    /**
     * How often a stream that holds its {@code maxTasks} checks them against the queue, to free the slots of
     * tasks answered on another node or whose lease expired. Answers on this node free the slot at once.
     */
    private Duration verifyInterval = Duration.ofSeconds(1);
}
