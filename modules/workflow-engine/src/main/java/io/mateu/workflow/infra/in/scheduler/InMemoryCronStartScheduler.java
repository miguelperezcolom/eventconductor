package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.services.IngressRouter;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Cron scanner for memory persistence (the default mode): starts a process instance for
 * every occurrence of an ACTIVE definition's cron expression. A single JVM needs no leader
 * election, so a plain scheduled executor replaces the advisory-lock loop of
 * {@link CronStartScheduler}.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "memory", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class InMemoryCronStartScheduler implements SchedulerPass {

    final WorkflowDefinitionRepository workflowDefinitionRepository;
    final io.mateu.workflow.application.out.CronScheduleRepository cronScheduleRepository;
    final io.mateu.workflow.application.out.SchedulePauseRepository schedulePauseRepository;
    final IngressRouter ingressRouter;

    @org.springframework.beans.factory.annotation.Value("${workflow.cron-scan-interval-ms:10000}")
    long scanIntervalMs;

    @org.springframework.beans.factory.annotation.Value("${workflow.cron-enabled:true}")
    boolean enabled;

    @org.springframework.beans.factory.annotation.Value("${" + BACKGROUND_PROPERTY + ":true}")
    boolean background = true;

    /** Per schedule, the occurrence fired last; the Mongo scheduler keeps it in the database between scans. */
    protected final Map<String, ZonedDateTime> lastFireTimes = new ConcurrentHashMap<>();

    /** Per schedule, the business key of the process it started last ({@code overlap: skip}). */
    protected final Map<String, String> lastBusinessKeys = new ConcurrentHashMap<>();

    /** Per business key of {@link #lastBusinessKeys}, when that process was asked for. */
    protected final Map<String, Instant> requestedAt = new ConcurrentHashMap<>();

    /** How long a process asked for and not created yet counts as running ({@code overlap: skip}): as a singleton's. */
    @org.springframework.beans.factory.annotation.Value("${workflow.flow-control.creation-grace:PT5M}")
    java.time.Duration creationGrace = java.time.Duration.ofMinutes(5);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    protected io.mateu.workflow.application.out.ProcessRepository processRepository;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        var thread = new Thread(r, "workflow-cron-scheduler");
        thread.setDaemon(true);
        return thread;
    });

    @PostConstruct
    public void start() {
        if (!enabled || !background) {
            return;
        }
        executor.scheduleWithFixedDelay(this::scan, scanIntervalMs, scanIntervalMs, TimeUnit.MILLISECONDS);
    }

    io.mateu.workflow.infra.out.async.ShutdownGrace shutdownGrace = new io.mateu.workflow.infra.out.async.ShutdownGrace(10_000);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void shutdownGrace(io.mateu.workflow.infra.out.async.ShutdownGrace shutdownGrace) {
        this.shutdownGrace = shutdownGrace;
    }

    /** Without an outbox to hand it to, what it starts runs on this thread: it is let to end. */
    @PreDestroy
    public void stop() {
        shutdownGrace.shutdown(log, executor, "the cron scan");
    }

    private void scan() {
        try {
            runOnce();
        } catch (Throwable e) {
            log.error("Error checking cron process starts", e);
        }
    }

    /**
     * One cron scan: starts a process for every occurrence elapsed since the last scan. Does nothing
     * when cron starts are off ({@code workflow.cron-enabled=false}).
     */
    @Override
    public int runOnce() {
        if (!enabled) {
            return 0;
        }
        var started = new java.util.concurrent.atomic.AtomicInteger();
        var state = new CronStarts.State(lastFireTimes, lastBusinessKeys, requestedAt);
        var now = EngineClock.instant();
        CronStarts.fireDue(workflowDefinitionRepository, cronScheduleRepository, schedulePauseRepository,
                request -> {
                    started.incrementAndGet();
                    ingressRouter.route(request);
                },
                state, CronStarts.unfinishedIn(processRepository, state, creationGrace, now), now);
        return started.get();
    }

    /**
     * The earliest occurrence of any tracked schedule strictly after the last one this scheduler
     * fired, or empty when there is none — what a caller skipping time needs in order to stop the
     * clock at each occurrence instead of jumping past it.
     */
    public java.util.Optional<Instant> nextOccurrence() {
        if (!enabled) {
            return java.util.Optional.empty();
        }
        return CronStarts.nextOccurrence(workflowDefinitionRepository, cronScheduleRepository, schedulePauseRepository,
                lastFireTimes, EngineClock.instant());
    }
}
