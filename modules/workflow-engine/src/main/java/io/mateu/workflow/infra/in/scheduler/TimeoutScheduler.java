package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.UpstreamEventPublisher;
import io.mateu.workflow.infra.out.persistence.DbLockDialect;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Periodically asks the repository for the step executions whose deadline has passed and emits
 * TimeoutCheckRequested events for expired step timeouts and TimerCheckRequested events for due
 * TIMER steps. Only active in JPA mode (requires JdbcTemplate for the advisory lock).
 * The advisory lock (777888999L) ensures only one pod runs the query at a time.
 *
 * <p>The query is an indexed range scan over the materialised deadline, so its cost tracks the
 * work that is due — normally none — and not the number of steps waiting. That is what keeps the
 * engine's own workload (long waits: a TIMER pending for weeks) free between tick and due moment,
 * and it is why the single-pod lock is not a bottleneck: there is almost nothing to hold it for.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
@Slf4j
public class TimeoutScheduler implements SchedulerPass {

    // Advisory lock ids in use: 222333444 (CronStartScheduler),
    // 444555666 (EmbeddedOutboxRelay), 777888999 (here). Keep them distinct.
    private static final long LOCK_ID = 777888999L;

    final StepExecutionRepository stepExecutionRepository;
    final UpstreamEventPublisher upstreamEventPublisher;
    final JdbcTemplate jdbcTemplate;
    final DbLockDialect dbLockDialect;

    @org.springframework.beans.factory.annotation.Value("${workflow.timeout-scan-interval-ms:10000}")
    long scanIntervalMs;

    @org.springframework.beans.factory.annotation.Value("${" + BACKGROUND_PROPERTY + ":true}")
    boolean background = true;

    /** Which processes cannot be opened now; absent in an instance built by hand. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.UnreadableProcesses unreadable;

    private volatile boolean running = true;
    private Thread timeoutSchedulerThread;

    @PostConstruct
    public void start() {
        if (!background) {
            return;
        }
        timeoutSchedulerThread = new Thread(() -> {
            try {
                while (running) {
                    try {
                        runOnce();
                    } catch (Throwable e) {
                        if (running) {
                            log.error("Error checking step timeouts", e);
                        }
                    }
                    if (running) {
                        Thread.sleep(scanIntervalMs);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "workflow-timeout-scheduler");
        timeoutSchedulerThread.setDaemon(true);
        timeoutSchedulerThread.start();
    }

    /**
     * One deadline scan under the cluster-wide advisory lock: signals every process with an expired
     * timeout, a due TIMER or a due retry. Zero when another pod holds the lock.
     */
    @Override
    public int runOnce() {
        var signalled = new java.util.concurrent.atomic.AtomicInteger();
        jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
            if (!dbLockDialect.tryLock(con, LOCK_ID)) return null;
            try {
                signalled.set(StepDeadlines.signal(stepExecutionRepository.findDue(EngineClock.now()), upstreamEventPublisher,
                        processId -> unreadable == null || unreadable.canRead(processId), () -> running));
            } finally {
                dbLockDialect.unlock(con, LOCK_ID);
            }
            return null;
        });
        return signalled.get();
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (timeoutSchedulerThread != null) {
            timeoutSchedulerThread.interrupt();
        }
    }

}
