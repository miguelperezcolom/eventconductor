package io.mateu.workflow.infra.out.cache;

import io.mateu.workflow.application.out.RuleSource;
import io.mateu.workflow.domain.Rule;
import io.mateu.workflow.domain.RuleType;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CachingRuleSourceTest {

    static Rule rule(String id) {
        return new Rule(id, id, null, RuleType.EXPRESSION, 1, 0, null, null, List.of(),
                null, null, null, null);
    }

    static class CountingSource implements RuleSource {
        final List<Rule> rules = new ArrayList<>(List.of(rule("r1")));
        final AtomicInteger findAllCalls = new AtomicInteger();
        volatile boolean down;

        @Override
        public Optional<Rule> findById(String id) {
            failIfDown();
            return rules.stream().filter(r -> r.id().equals(id)).findFirst();
        }

        @Override
        public List<Rule> findAll() {
            findAllCalls.incrementAndGet();
            failIfDown();
            return List.copyOf(rules);
        }

        private void failIfDown() {
            if (down) {
                throw new IllegalStateException("Cannot reach the rule catalog");
            }
        }
    }

    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void loadsOnceWithinTtl() {
        var delegate = new CountingSource();
        var clock = new MutableClock();
        var cache = new CachingRuleSource(delegate, Duration.ofMinutes(5), clock);

        cache.findAll();
        cache.findById("r1");
        cache.findAll();

        assertThat(delegate.findAllCalls).hasValue(1);
    }

    @Test
    void reloadsAfterTtlExpires() {
        var delegate = new CountingSource();
        var clock = new MutableClock();
        var cache = new CachingRuleSource(delegate, Duration.ofMinutes(5), clock);

        cache.findAll();
        clock.now = clock.now.plus(Duration.ofMinutes(6));
        cache.findAll();

        assertThat(delegate.findAllCalls).hasValue(2);
    }

    @Test
    void zeroTtlNeverExpires() {
        var delegate = new CountingSource();
        var clock = new MutableClock();
        var cache = new CachingRuleSource(delegate, Duration.ZERO, clock);

        cache.findAll();
        clock.now = clock.now.plus(Duration.ofDays(365));
        cache.findAll();

        assertThat(delegate.findAllCalls).hasValue(1);
    }

    @Test
    void missGoesToDelegateAndIsCached() {
        var delegate = new CountingSource();
        var cache = new CachingRuleSource(delegate, Duration.ofMinutes(5), new MutableClock());
        cache.findAll();
        delegate.rules.add(rule("r2"));

        assertThat(cache.findById("r2")).isPresent();
        assertThat(cache.findAll()).hasSize(2);
    }

    @Test
    void putAndInvalidateUpdateTheCacheInPlace() {
        var delegate = new CountingSource();
        var cache = new CachingRuleSource(delegate, Duration.ZERO, new MutableClock());
        cache.findAll();

        cache.put(rule("pushed"));
        assertThat(cache.findById("pushed")).isPresent();

        cache.invalidate("r1");
        delegate.rules.clear();
        assertThat(cache.findById("r1")).isEmpty();
    }

    @Test
    void explicitRefreshReloads() {
        var delegate = new CountingSource();
        var cache = new CachingRuleSource(delegate, Duration.ZERO, new MutableClock());
        cache.findAll();
        delegate.rules.add(rule("r2"));

        cache.refresh();

        assertThat(cache.findAll()).hasSize(2);
    }

    /** The cache was emptied before the catalog was asked, so a catalog that is down took every rule with it. */
    @Test
    void aFailedExplicitRefreshLeavesTheCacheAsItWas() {
        var delegate = new CountingSource();
        var cache = new CachingRuleSource(delegate, Duration.ZERO, new MutableClock());
        cache.findAll();
        delegate.down = true;

        assertThatThrownBy(cache::refresh).hasMessageContaining("Cannot reach the rule catalog");

        assertThat(cache.findById("r1")).isPresent();
        assertThat(cache.findAll()).hasSize(1);
    }

    @Test
    void anExpiredCacheKeepsAnsweringWhileTheCatalogIsDownAndReloadsWhenItIsBack() {
        var delegate = new CountingSource();
        var clock = new MutableClock();
        var cache = new CachingRuleSource(delegate, Duration.ofMinutes(5), clock);
        cache.findAll();
        delegate.down = true;
        clock.now = clock.now.plus(Duration.ofMinutes(6));

        assertThat(cache.findById("r1")).isPresent();
        assertThat(cache.findAll()).hasSize(1);
        // one attempt, not one per call: the catalog is asked again only after the retry delay
        assertThat(delegate.findAllCalls).hasValue(2);

        delegate.down = false;
        delegate.rules.add(rule("r2"));
        clock.now = clock.now.plus(CachingRuleSource.RETRY_AFTER_FAILURE).plusMillis(1);

        assertThat(cache.findAll()).hasSize(2);
        assertThat(delegate.findAllCalls).hasValue(3);
    }

    /** A source whose catalog, once {@code hangs}, answers only when it is let go. */
    private static class HangingSource extends CountingSource {
        final java.util.concurrent.CountDownLatch letGo = new java.util.concurrent.CountDownLatch(1);
        volatile boolean hangs;

        @Override
        public List<Rule> findAll() {
            var hanging = hangs;
            var answer = super.findAll();
            if (hanging) {
                try {
                    letGo.await(60, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return List.copyOf(rules);
            }
            return answer;
        }
    }

    /** A catalog that takes the connection and does not answer held every evaluation for as long as it hung. */
    @Test
    void evaluationsGoOnWithTheRulesHeldWhileTheCatalogDoesNotAnswer() throws Exception {
        var delegate = new HangingSource();
        var clock = new MutableClock();
        var cache = new CachingRuleSource(delegate, Duration.ofMinutes(5), clock);
        cache.findAll();
        delegate.hangs = true;
        delegate.rules.add(rule("r2"));
        clock.now = clock.now.plus(Duration.ofMinutes(6));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var evaluations = new ArrayList<java.util.concurrent.Future<Optional<Rule>>>();
            for (int i = 0; i < 200; i++) {
                evaluations.add(pool.submit(() -> cache.findById("r1")));
            }
            for (var evaluation : evaluations) {
                assertThat(evaluation.get(30, java.util.concurrent.TimeUnit.SECONDS)).isPresent();
            }
            // One request to the catalog, not one per evaluation, and it is still waiting.
            assertThat(delegate.findAllCalls).hasValue(2);
            assertThat(cache.findAll()).hasSize(1);
        } finally {
            delegate.letGo.countDown();
            pool.shutdownNow();
        }
        // What it answers in the end is what is used from then on.
        var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (cache.findAll().size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(cache.findAll()).hasSize(2);
        assertThat(delegate.findAllCalls).hasValue(2);
    }

    /** A rule the cache does not hold needs the catalog, but no longer than any other evaluation waits for it. */
    @Test
    void aRuleNotHeldIsNotWaitedForLongerThanAReloadAndIsHeldWhenItComes() throws Exception {
        var letGo = new java.util.concurrent.CountDownLatch(1);
        var asked = new AtomicInteger();
        var delegate = new CountingSource() {
            @Override
            public Optional<Rule> findById(String id) {
                asked.incrementAndGet();
                try {
                    letGo.await(60, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return super.findById(id);
            }
        };
        var cache = new CachingRuleSource(delegate, Duration.ofMinutes(5), new MutableClock());
        cache.findAll();
        delegate.rules.add(rule("new"));
        var evaluator = new io.mateu.workflow.application.services.RuleEvaluator(cache);
        try {
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(() -> evaluator.evaluate("new", java.util.Map.of()))
                        .isInstanceOfSatisfying(io.mateu.workflow.application.services.RuleUnreadableException.class,
                                e -> assertThat(e.retryable()).isTrue())
                        .hasMessageContaining("new").hasMessageContaining("has not answered");
            }
            // The second one waited for the request of the first.
            assertThat(asked).hasValue(1);
            assertThat(cache.findById("r1")).isPresent();
        } finally {
            letGo.countDown();
        }
        var deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (cache.findAll().size() < 2 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(evaluator.evaluate("new", java.util.Map.of()).matched()).isTrue();
        assertThat(asked).hasValue(1);
    }

    /** The answer was read before the event that says what changed. */
    @Test
    void aSlowAnswerDoesNotUndoWhatAnEventSaidMeanwhile() throws Exception {
        for (var removed : java.util.List.of(true, false)) {
            var read = new java.util.concurrent.CountDownLatch(1);
            var letGo = new java.util.concurrent.CountDownLatch(1);
            var asked = new AtomicInteger();
            var old = rule("new");
            var delegate = new CountingSource() {
                @Override
                public Optional<Rule> findById(String id) {
                    if (asked.incrementAndGet() > 1) {
                        return Optional.empty();
                    }
                    read.countDown();
                    try {
                        letGo.await(60, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return Optional.of(old);
                }
            };
            var cache = new CachingRuleSource(delegate, Duration.ZERO, new MutableClock());
            cache.findAll();
            var asking = new Thread(() -> {
                try {
                    cache.findById("new");
                } catch (RuntimeException tooSlow) {
                    // it can be tried again
                }
            });
            asking.start();
            read.await(60, java.util.concurrent.TimeUnit.SECONDS);
            var newer = rule("new");
            if (removed) {
                cache.invalidate("new");
            } else {
                cache.put(newer);
            }
            letGo.countDown();
            asking.join(60_000);
            Thread.sleep(300);

            if (removed) {
                assertThat(cache.findById("new")).isEmpty();
            } else {
                assertThat(cache.findById("new")).containsSame(newer);
            }
        }
    }

    /** With nothing loaded there is nothing to go on with: everyone waits for the first answer. */
    @Test
    void theFirstLoadIsWaitedFor() throws Exception {
        var delegate = new HangingSource();
        delegate.hangs = true;
        var cache = new CachingRuleSource(delegate, Duration.ofMinutes(5), new MutableClock());
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> cache.findById("r1"));
            var second = pool.submit(() -> cache.findById("r1"));
            Thread.sleep(CachingRuleSource.WAIT_FOR_RELOAD.toMillis() + 200);
            assertThat(first.isDone()).isFalse();
            assertThat(second.isDone()).isFalse();
            delegate.letGo.countDown();
            assertThat(first.get(30, java.util.concurrent.TimeUnit.SECONDS)).isPresent();
            assertThat(second.get(30, java.util.concurrent.TimeUnit.SECONDS)).isPresent();
            assertThat(delegate.findAllCalls).hasValue(1);
        } finally {
            delegate.letGo.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void aCacheThatNeverLoadedHasNothingToServeAndFails() {
        var delegate = new CountingSource();
        delegate.down = true;
        var cache = new CachingRuleSource(delegate, Duration.ofMinutes(5), new MutableClock());

        assertThatThrownBy(() -> cache.findById("r1")).hasMessageContaining("Cannot reach the rule catalog");

        delegate.down = false;
        assertThat(cache.findById("r1")).isPresent();
    }

    /** A reader never sees the catalog half loaded: the content is replaced in one step. */
    @Test
    void aReloadIsNotVisibleUntilItIsComplete() {
        var seenDuringReload = new ArrayList<Integer>();
        var holder = new CachingRuleSource[1];
        var delegate = new CountingSource() {
            @Override
            public List<Rule> findAll() {
                if (holder[0] != null && findAllCalls.get() > 0) {
                    // what a concurrent reader would be given while the catalog is still answering
                    seenDuringReload.add(holder[0].findAll().size());
                }
                return super.findAll();
            }
        };
        var cache = new CachingRuleSource(delegate, Duration.ZERO, new MutableClock());
        holder[0] = cache;
        cache.findAll();

        cache.refresh();

        assertThat(seenDuringReload).containsExactly(1);
    }
}
