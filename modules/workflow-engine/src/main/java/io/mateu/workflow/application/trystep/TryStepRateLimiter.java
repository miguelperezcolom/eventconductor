package io.mateu.workflow.application.trystep;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A per-caller budget of tries a minute (fixed one-minute windows) — a try executes real calls against real
 * services and a model's tokens cost money, so an IDE in a loop must not turn into a load test. In memory: a
 * budget per engine instance, which is what it is for.
 */
final class TryStepRateLimiter {

    /** Past this many callers tracked, windows that have ended are dropped. */
    private static final int MAX_TRACKED = 10_000;

    private final int perMinute;
    private final Clock clock;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    private record Window(long minute, int used) {
    }

    TryStepRateLimiter(int perMinute, Clock clock) {
        this.perMinute = perMinute;
        this.clock = clock;
    }

    /**
     * Takes one try from {@code caller}'s budget.
     *
     * @return 0 when taken; otherwise the seconds until the budget refills
     */
    long acquire(String caller) {
        if (perMinute <= 0) {
            return 0;
        }
        long now = clock.millis();
        long minute = now / 60_000;
        if (windows.size() > MAX_TRACKED) {
            windows.values().removeIf(window -> window.minute() < minute);
        }
        var window = windows.compute(caller, (key, current) -> current == null || current.minute() != minute
                ? new Window(minute, 1) : new Window(minute, current.used() + 1));
        if (window.used() <= perMinute) {
            return 0;
        }
        return Math.max(1, ((minute + 1) * 60_000 - now + 999) / 1000);
    }
}
