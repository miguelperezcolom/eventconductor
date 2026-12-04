package io.mateu.workflow.worker.camel;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * At most {@code permits} sends per period, spaced evenly: each send takes the next free slot and waits
 * for it. A send whose slot is further away than the endpoint's timeout does not wait at all — it fails,
 * retryable, so a worker thread is never held for longer than a send may take. Per worker instance.
 */
final class RateLimit {

    private static final Pattern SPEC = Pattern.compile("\\s*(\\d+)\\s*/\\s*(s|sec|second|m|min|minute|h|hour)\\s*");

    private final long intervalNanos;
    private final LongSupplier clock;
    private final Sleeper sleeper;
    private long nextSlot;

    interface Sleeper {
        void sleep(long nanos) throws InterruptedException;
    }

    RateLimit(long intervalNanos, LongSupplier clock, Sleeper sleeper) {
        this.intervalNanos = intervalNanos;
        this.clock = clock;
        this.sleeper = sleeper;
        this.nextSlot = Long.MIN_VALUE;
    }

    /** {@code 20/s}, {@code 100/m}, {@code 1000/h}; null or blank → no limit. */
    static RateLimit parse(String spec, String owner) {
        if (spec == null || spec.isBlank()) {
            return null;
        }
        var matcher = SPEC.matcher(spec);
        if (!matcher.matches() || Long.parseLong(matcher.group(1)) <= 0) {
            throw new IllegalArgumentException(owner + ".rate: '" + spec + "' is not a rate like 20/s, 100/m or 1000/h");
        }
        long period = switch (matcher.group(2).charAt(0)) {
            case 's' -> TimeUnit.SECONDS.toNanos(1);
            case 'm' -> TimeUnit.MINUTES.toNanos(1);
            default -> TimeUnit.HOURS.toNanos(1);
        };
        return new RateLimit(period / Long.parseLong(matcher.group(1)), System::nanoTime, TimeUnit.NANOSECONDS::sleep);
    }

    long intervalNanos() {
        return intervalNanos;
    }

    /**
     * Waits for the next slot. @return false, without taking a slot, when that slot is more than
     * {@code maxWait} away.
     */
    boolean acquire(Duration maxWait) throws InterruptedException {
        long wait;
        synchronized (this) {
            long now = clock.getAsLong();
            long slot = nextSlot == Long.MIN_VALUE ? now : Math.max(now, nextSlot);
            wait = slot - now;
            if (wait > maxWait.toNanos()) {
                return false;
            }
            nextSlot = slot + intervalNanos;
        }
        if (wait > 0) {
            sleeper.sleep(wait);
        }
        return true;
    }
}
