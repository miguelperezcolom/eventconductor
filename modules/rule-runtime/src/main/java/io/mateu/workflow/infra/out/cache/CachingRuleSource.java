package io.mateu.workflow.infra.out.cache;

import io.mateu.workflow.application.out.RuleRuntimeMetrics;
import io.mateu.workflow.application.out.RuleSource;
import io.mateu.workflow.application.services.RuleUnreadableException;
import io.mateu.workflow.domain.Rule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Caching decorator over a remote RuleSource (REST or gRPC). The whole catalog
 * is loaded on first use and re-loaded when the TTL expires; a TTL of zero
 * means entries never expire (refresh only on demand or via catalog Kafka
 * events, which call {@link #put} / {@link #invalidate}).
 *
 * <p>A reload replaces the content in one step, once the catalog has answered: readers see the previous
 * catalog or the new one, never a partly filled one, and a catalog that cannot be reached leaves the
 * previous content in place. When it is the TTL that asked, the reload runs aside: an evaluation waits for it
 * at most {@link #WAIT_FOR_RELOAD} and then goes on with the rules already held, and a reload that fails is
 * tried again after {@link #RETRY_AFTER_FAILURE}. There is no age at which the held rules stop being used:
 * old rules are better than no answer, and the log says how old they are. Only a cache that never loaded has
 * nothing to serve: there every caller waits, and fails if the catalog does.
 */
public class CachingRuleSource implements RuleSource {

    private static final Logger log = LoggerFactory.getLogger(CachingRuleSource.class);

    private final RuleSource delegate;
    private final Duration ttl;
    private final Clock clock;
    private final RuleRuntimeMetrics metrics;
    /** How long the stale content is served before the catalog is asked again after a failed reload (at most the TTL). */
    static final Duration RETRY_AFTER_FAILURE = Duration.ofSeconds(10);

    /** How long an evaluation waits for a reload, counted from its start, before it goes on with the rules held. */
    static final Duration WAIT_FOR_RELOAD = Duration.ofMillis(500);

    private volatile Map<String, Rule> cache = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Optional<Rule>>> fetching = new ConcurrentHashMap<>();
    private volatile boolean loaded;
    /** When the content stops being fresh; meaningless until {@link #loaded}, never reached with a zero TTL. */
    private volatile long staleAt;
    private volatile long loadedAt;
    private final Object reloadLock = new Object();
    /** The last reload the TTL asked for; guarded by {@link #reloadLock}. */
    private Reload reload;

    public CachingRuleSource(RuleSource delegate, Duration ttl) {
        this(delegate, ttl, Clock.systemUTC());
    }

    public CachingRuleSource(RuleSource delegate, Duration ttl, Clock clock) {
        this(delegate, ttl, clock, RuleRuntimeMetrics.NOOP);
    }

    // metrics defaults to NOOP so the cache still works as a plain library with no Spring
    public CachingRuleSource(RuleSource delegate, Duration ttl, RuleRuntimeMetrics metrics) {
        this(delegate, ttl, Clock.systemUTC(), metrics);
    }

    public CachingRuleSource(RuleSource delegate, Duration ttl, Clock clock, RuleRuntimeMetrics metrics) {
        this.delegate = delegate;
        this.ttl = ttl != null ? ttl : Duration.ZERO;
        this.clock = clock;
        this.metrics = metrics != null ? metrics : RuleRuntimeMetrics.NOOP;
    }

    @Override
    public Optional<Rule> findById(String id) {
        ensureFresh();
        var cached = cache.get(id);
        if (cached != null) {
            metrics.cacheHit(id);
            return Optional.of(cached);
        }
        metrics.cacheMiss(id);
        return fetchAside(id);
    }

    /**
     * A rule the cache does not hold, a new one say, asked for on a thread of its own: its evaluation waits as long
     * as any other does for the catalog, and then fails so that it can be tried again. The answer, when it comes, is
     * held for that. One request for a rule at a time.
     */
    private Optional<Rule> fetchAside(String id) {
        var answer = new CompletableFuture<Optional<Rule>>();
        var asked = fetching.putIfAbsent(id, answer);
        if (asked == null) {
            asked = answer;
            var thread = new Thread(() -> {
                try {
                    var fetched = delegate.findById(id);
                    answer.complete(fetched);
                    hold(id, answer, fetched);
                } catch (Throwable e) {
                    answer.completeExceptionally(e);
                } finally {
                    fetching.remove(id, answer);
                }
            }, "rule-cache-fetch");
            thread.setDaemon(true);
            thread.start();
        }
        try {
            return asked.get(WAIT_FOR_RELOAD.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuleUnreadableException("Interrupted while asking the catalog for rule " + id, e, true);
        } catch (TimeoutException e) {
            throw new RuleUnreadableException("Rule " + id + " is not among the rules held, and the rule catalog has not"
                    + " answered in " + WAIT_FOR_RELOAD.toMillis() + " ms. It can be tried again", e, true);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new RuleUnreadableException("Rule " + id + " could not be read", e.getCause(), true);
        }
    }

    /** Not when the rule was changed, removed or loaded with the rest since it was asked for: this answer may be older. */
    private synchronized void hold(String id, CompletableFuture<Optional<Rule>> answer, Optional<Rule> fetched) {
        if (fetching.get(id) == answer) {
            fetched.ifPresent(rule -> cache.put(rule.id(), rule));
        }
    }

    @Override
    public List<Rule> findAll() {
        ensureFresh();
        return List.copyOf(cache.values());
    }

    /**
     * Reloads the whole catalog. The new content is built aside and swapped in only when the catalog has
     * answered; when it fails, the exception reaches the caller and the cache is what it was.
     */
    @Override
    public synchronized void refresh() {
        var fresh = new ConcurrentHashMap<String, Rule>();
        delegate.findAll().forEach(rule -> fresh.put(rule.id(), rule));
        cache = fresh;
        fetching.clear();
        loadedAt = clock.millis();
        staleAt = loadedAt + ttl.toMillis();
        loaded = true;
        log.info("Rule cache refreshed: {} rules", fresh.size());
    }

    // synchronized with refresh(): an event that arrives while the catalog is being re-read is applied to
    // the content that replaces it, not to the one about to be dropped
    public synchronized void put(Rule rule) {
        cache.put(rule.id(), rule);
        fetching.remove(rule.id());
    }

    public synchronized void invalidate(String id) {
        cache.remove(id);
        fetching.remove(id);
    }

    private void ensureFresh() {
        if (!loaded) {
            loadFirst();
        } else if (isStale()) {
            waitFor(reloadAside());
        }
    }

    private boolean isStale() {
        return !loaded || (!ttl.isZero() && clock.millis() > staleAt);
    }

    /** Nothing to fall back on: every caller waits for the catalog, and its failure is theirs. */
    private synchronized void loadFirst() {
        if (!loaded) {
            refresh();
        }
    }

    /** The reload under way, or a new one, on a thread of its own: the callers have rules to go on with. */
    private Reload reloadAside() {
        synchronized (reloadLock) {
            if (reload == null || (reload.done().isDone() && isStale())) {
                var started = new Reload(new CompletableFuture<>(), System.nanoTime());
                reload = started;
                var thread = new Thread(() -> {
                    try {
                        reload();
                    } finally {
                        started.done().complete(null);
                    }
                }, "rule-cache-reload");
                thread.setDaemon(true);
                thread.start();
            }
            return reload;
        }
    }

    /**
     * A catalog that answers as usual is worth the moment it takes, and its new rules are used at once. The wait
     * counts from when the reload began, so a catalog that hangs costs it once and not in every evaluation.
     */
    private static void waitFor(Reload reload) {
        var left = WAIT_FOR_RELOAD.toNanos() - (System.nanoTime() - reload.startedAt());
        if (left <= 0) {
            return;
        }
        try {
            reload.done().get(left, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            log.debug("Going on with the rules held while the catalog answers");
        }
    }

    private void reload() {
        try {
            refresh();
        } catch (RuntimeException e) {
            var retryAfter = ttl.compareTo(RETRY_AFTER_FAILURE) < 0 ? ttl : RETRY_AFTER_FAILURE;
            staleAt = clock.millis() + retryAfter.toMillis();
            log.warn("Could not refresh the rule cache; still serving the {} rules loaded {} ago, next attempt in {}",
                    cache.size(), Duration.ofMillis(clock.millis() - loadedAt), retryAfter, e);
        }
    }

    private record Reload(CompletableFuture<Void> done, long startedAt) {
    }
}
