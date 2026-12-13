package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.application.services.BatchOperationService;
import io.mateu.workflow.infra.config.BatchOperationProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The batch operations runner: every {@code workflow.batch-operations.poll-interval} it works one page of
 * the oldest active batch ({@link BatchOperationService#runNextPage}).
 *
 * <p>On a database, one pod at a time: the page runs under an advisory lock, like the retention purge and
 * the cron and timeout scanners, so two pods never walk the same batch and act on a process twice. The
 * cursor and the counters are saved after every page, so a pod that dies mid-batch loses at most the
 * page in hand — whichever pod takes the lock next carries on from the cursor, and a command repeated on
 * a process already moved is refused by its status rule and counted as skipped. In memory mode there is
 * one JVM and no lock to take.
 *
 * <p>Off with {@code workflow.batch-operations.enabled=false}: batches are still created and cancelled,
 * and wait as CREATED. A failed page is logged and tried again on the next tick. A {@link SchedulerPass}:
 * with {@code workflow.schedulers.background=false} the loop does not start and {@link #runOnce()} — the
 * test kit's — is the only driver.
 */
@Component
@Slf4j
public class BatchOperationJob implements SchedulerPass {

    // Advisory lock ids in use: 222333444 (CronStartScheduler), 333444555 (AnalyticsRollupProjector),
    // 444555666 (EmbeddedOutboxRelay), 555666777 (ProcessRetentionJob), 777888999 (TimeoutScheduler),
    // 888999111 (LockLeaseReaper), 666777888 (here). Keep them distinct.
    static final long LOCK_ID = 666777888L;

    final BatchOperationService service;
    final BatchOperationProperties properties;
    /** One node at a time on a shared database; {@link SchedulerLock#LOCAL} when there is none. */
    final ObjectProvider<SchedulerLock> lock;

    private ScheduledExecutorService runner;

    @org.springframework.beans.factory.annotation.Value("${" + BACKGROUND_PROPERTY + ":true}")
    boolean background = true;

    public BatchOperationJob(BatchOperationService service, BatchOperationProperties properties,
                             ObjectProvider<SchedulerLock> lock) {
        this.service = service;
        this.properties = properties;
        this.lock = lock;
    }

    @PostConstruct
    void start() {
        var interval = properties.getPollInterval();
        if (!properties.isEnabled() || interval == null || interval.isZero() || interval.isNegative()) {
            log.info("Batch operations runner is off on this node (workflow.batch-operations.enabled)");
            return;
        }
        if (!background) {
            // workflow.schedulers.background=false: a test kit drives it through runOnce().
            return;
        }
        runner = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "batch-operations");
            thread.setDaemon(true);
            return thread;
        });
        runner.scheduleWithFixedDelay(this::runQuietly, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (runner != null) {
            runner.shutdownNow();
        }
    }

    void runQuietly() {
        try {
            runOnce();
        } catch (Exception e) {
            log.warn("Batch operations page failed, will try again next interval", e);
        }
    }

    /**
     * One page of the oldest active batch, on the calling thread, under the advisory lock when there is a
     * database — as the background loop runs it.
     *
     * @return the processes the page visited (at least 1 when a batch was worked on); 0 when there was
     *         none, or another pod holds the lock
     */
    @Override
    public int runOnce() {
        if (!properties.isEnabled()) {
            return 0;
        }
        var worked = new int[1];
        // Another pod holding the lock is running batches: this one visited nothing.
        lock.getIfAvailable(() -> SchedulerLock.LOCAL).runExclusively(LOCK_ID, () -> worked[0] = service.runPage());
        return worked[0];
    }
}
