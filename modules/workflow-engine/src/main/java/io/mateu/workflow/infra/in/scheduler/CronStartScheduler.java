package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.services.IngressRouter;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.infra.out.persistence.DbLockDialect;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Periodically starts process instances for ACTIVE workflow definitions that declare a cron
 * expression. Only active in JPA mode (requires JdbcTemplate for the advisory lock).
 * The advisory lock (222333444L) ensures only one pod runs the scan at a time; across pods
 * the deterministic business key (definition id + occurrence time) makes duplicate creation
 * requests collapse into a single process through the creation idempotency guard.
 *
 * <p>What each schedule fired last is read from {@code cron_state} before the scan and written back after it,
 * under the lock: a restart, or the lock moving to another pod, goes on from there — missed occurrences
 * handled by the schedule's {@code misfire}.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
@Slf4j
public class CronStartScheduler implements SchedulerPass {

    // Advisory lock ids in use: 222333444 (here), 444555666 (EmbeddedOutboxRelay),
    // 777888999 (TimeoutScheduler). Keep them distinct.
    private static final long LOCK_ID = 222333444L;

    final WorkflowDefinitionRepository workflowDefinitionRepository;
    final io.mateu.workflow.application.out.CronScheduleRepository cronScheduleRepository;
    final io.mateu.workflow.application.out.SchedulePauseRepository schedulePauseRepository;
    final IngressRouter ingressRouter;
    final JdbcTemplate jdbcTemplate;
    final DbLockDialect dbLockDialect;

    @org.springframework.beans.factory.annotation.Value("${workflow.cron-scan-interval-ms:10000}")
    long scanIntervalMs;

    @org.springframework.beans.factory.annotation.Value("${workflow.cron-enabled:true}")
    boolean enabled;

    @org.springframework.beans.factory.annotation.Value("${" + BACKGROUND_PROPERTY + ":true}")
    boolean background = true;

    private final Map<String, ZonedDateTime> lastFireTimes = new ConcurrentHashMap<>();
    private final Map<String, String> lastBusinessKeys = new ConcurrentHashMap<>();
    private final Map<String, java.time.Instant> requestedAt = new ConcurrentHashMap<>();

    /** How long a process asked for and not created yet counts as running ({@code overlap: skip}): as a singleton's. */
    @org.springframework.beans.factory.annotation.Value("${workflow.flow-control.creation-grace:PT5M}")
    java.time.Duration creationGrace = java.time.Duration.ofMinutes(5);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.infra.out.persistence.CronStateEntityRepository cronStateRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.out.ProcessRepository processRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    FleetRuns fleetRuns;

    private volatile boolean running = true;
    private Thread cronSchedulerThread;

    @PostConstruct
    public void start() {
        if (!enabled || !background) {
            return;
        }
        cronSchedulerThread = new Thread(() -> {
            try {
                while (running) {
                    try {
                        runOnce();
                    } catch (Throwable e) {
                        if (running) {
                            log.error("Error checking cron process starts", e);
                        }
                    }
                    if (running) {
                        Thread.sleep(scanIntervalMs);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "workflow-cron-scheduler");
        cronSchedulerThread.setDaemon(true);
        cronSchedulerThread.start();
    }

    /**
     * One cron scan under the cluster-wide advisory lock: starts a process for every occurrence
     * elapsed since the last scan. Zero when another pod holds the lock or cron starts are off.
     */
    @Override
    public int runOnce() {
        if (!enabled) {
            return 0;
        }
        var started = new java.util.concurrent.atomic.AtomicInteger();
        jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
            if (!dbLockDialect.tryLock(con, LOCK_ID)) return null;
            try {
                var stored = load();
                var state = new CronStarts.State(lastFireTimes, lastBusinessKeys, requestedAt);
                var now = EngineClock.instant();
                try {
                    CronStarts.fireDue(workflowDefinitionRepository, cronScheduleRepository, schedulePauseRepository,
                            request -> {
                                started.incrementAndGet();
                                ingressRouter.route(request);
                            }, state, CronStarts.unfinishedIn(processRepository, state, creationGrace, now, fleetRuns), now);
                } finally {
                    store(stored);
                }
            } finally {
                dbLockDialect.unlock(con, LOCK_ID);
            }
            return null;
        });
        return started.get();
    }

    /** What {@code cron_state} holds, into the maps the scan works on; the rows read, to write back changes only. */
    private Map<String, io.mateu.workflow.infra.out.persistence.CronStateEntity> load() {
        var stored = new java.util.HashMap<String, io.mateu.workflow.infra.out.persistence.CronStateEntity>();
        if (cronStateRepository == null) {
            return stored;      // a unit test without the table: the maps live in this node only
        }
        lastFireTimes.clear();
        lastBusinessKeys.clear();
        requestedAt.clear();
        for (var row : cronStateRepository.findAll()) {
            try {
                lastFireTimes.put(row.getTrackingKey(), ZonedDateTime.parse(row.getLastFire()));
                if (row.getLastBusinessKey() != null) {
                    lastBusinessKeys.put(row.getTrackingKey(), row.getLastBusinessKey());
                    requestedAt.put(row.getLastBusinessKey(), EngineClock.zoned(row.getUpdatedAt()).toInstant());
                }
                stored.put(row.getTrackingKey(), row);
            } catch (RuntimeException e) {
                log.warn("Ignoring unreadable cron state for {}: {}", row.getTrackingKey(), e.getMessage());
            }
        }
        return stored;
    }

    private void store(Map<String, io.mateu.workflow.infra.out.persistence.CronStateEntity> stored) {
        if (cronStateRepository == null) {
            return;
        }
        var changed = new java.util.ArrayList<io.mateu.workflow.infra.out.persistence.CronStateEntity>();
        lastFireTimes.forEach((trackingKey, last) -> {
            var row = stored.get(trackingKey);
            var lastFire = last.toString();
            var businessKey = lastBusinessKeys.get(trackingKey);
            if (row == null || !lastFire.equals(row.getLastFire())
                    || !java.util.Objects.equals(businessKey, row.getLastBusinessKey())) {
                // The row's time is when its last process was asked for: skipping an occurrence does not move it.
                var asked = businessKey == null ? null : requestedAt.get(businessKey);
                changed.add(new io.mateu.workflow.infra.out.persistence.CronStateEntity(stateKey(trackingKey),
                        trackingKey, lastFire, businessKey, asked == null ? EngineClock.now()
                                : java.time.LocalDateTime.ofInstant(asked, EngineClock.zone())));
            }
        });
        if (!changed.isEmpty()) {
            cronStateRepository.saveAll(changed);
        }
        var gone = stored.keySet().stream().filter(key -> !lastFireTimes.containsKey(key))
                .map(CronStartScheduler::stateKey).toList();
        if (!gone.isEmpty()) {
            cronStateRepository.deleteAllById(gone);
        }
    }

    static String stateKey(String trackingKey) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(trackingKey.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (cronSchedulerThread != null) {
            cronSchedulerThread.interrupt();
        }
    }

}
