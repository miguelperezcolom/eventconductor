package io.mateu.workflow.infra.out.cache;

import io.mateu.workflow.application.out.RuleRuntimeMetrics;
import io.mateu.workflow.application.out.RuleSource;
import io.mateu.workflow.domain.Rule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Caching decorator over a remote RuleSource (REST or gRPC). The whole catalog
 * is loaded on first use and re-loaded when the TTL expires; a TTL of zero
 * means entries never expire (refresh only on demand or via catalog Kafka
 * events, which call {@link #put} / {@link #invalidate}).
 *
 * <p>A reload replaces the content in one step, once the catalog has answered: readers see the previous
 * catalog or the new one, never a partly filled one, and a catalog that cannot be reached leaves the
 * previous content in place. When it is the TTL that asked, the rules already held keep answering and the
 * reload is tried again after {@link #RETRY_AFTER_FAILURE}; only a cache that never loaded has nothing to
 * serve, and fails.
 */
public class CachingRuleSource implements RuleSource {

    private static final Logger log = LoggerFactory.getLogger(CachingRuleSource.class);

    private final RuleSource delegate;
    private final Duration ttl;
    private final Clock clock;
    private final RuleRuntimeMetrics metrics;
    /** How long the stale content is served before the catalog is asked again after a failed reload (at most the TTL). */
    static final Duration RETRY_AFTER_FAILURE = Duration.ofSeconds(10);

    private volatile Map<String, Rule> cache = new ConcurrentHashMap<>();
    private volatile boolean loaded;
    /** When the content stops being fresh; meaningless until {@link #loaded}, never reached with a zero TTL. */
    private volatile long staleAt;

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
        var fetched = delegate.findById(id);
        fetched.ifPresent(rule -> cache.put(rule.id(), rule));
        return fetched;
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
        staleAt = clock.millis() + ttl.toMillis();
        loaded = true;
        log.info("Rule cache refreshed: {} rules", fresh.size());
    }

    // synchronized with refresh(): an event that arrives while the catalog is being re-read is applied to
    // the content that replaces it, not to the one about to be dropped
    public synchronized void put(Rule rule) {
        cache.put(rule.id(), rule);
    }

    public synchronized void invalidate(String id) {
        cache.remove(id);
    }

    private void ensureFresh() {
        if (isStale()) {
            refreshIfStale();
        }
    }

    private boolean isStale() {
        return !loaded || (!ttl.isZero() && clock.millis() > staleAt);
    }

    private synchronized void refreshIfStale() {
        if (!isStale()) {
            return; // another thread reloaded while this one waited
        }
        if (!loaded) {
            refresh(); // nothing to fall back on: the failure is the caller's
            return;
        }
        try {
            refresh();
        } catch (RuntimeException e) {
            var retryAfter = ttl.compareTo(RETRY_AFTER_FAILURE) < 0 ? ttl : RETRY_AFTER_FAILURE;
            staleAt = clock.millis() + retryAfter.toMillis();
            log.warn("Could not refresh the rule cache; still serving the {} rules loaded before, next attempt in {}",
                    cache.size(), retryAfter, e);
        }
    }
}
