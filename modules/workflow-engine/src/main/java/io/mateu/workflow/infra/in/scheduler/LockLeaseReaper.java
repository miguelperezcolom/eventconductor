package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.application.usecases.lock.ExpireLockLeasesUseCase;
import io.mateu.workflow.infra.config.ConditionalOnJpaOrMongo;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Periodically evicts held locks whose lease has expired — the crash backstop for a pod that took a
 * lock and died before releasing it. Runs with a store that outlives the pod (JPA, MongoDB); memory
 * mode is a single JVM whose locks die with it. One pod at a time runs it ({@link SchedulerLock}), so
 * the eviction query runs once per cluster per tick.
 *
 * <p>Deliberately infrequent: the lease is generous (15 min by default), so scanning every minute is
 * ample and keeps this off the hot path.
 */
@Service
@ConditionalOnJpaOrMongo
@RequiredArgsConstructor
@Slf4j
public class LockLeaseReaper implements SchedulerPass {

    // Advisory lock ids in use: 222333444 (CronStartScheduler), 444555666 (EmbeddedOutboxRelay),
    // 777888999 (TimeoutScheduler), 888999111 (here). Keep them distinct.
    private static final long LOCK_ID = 888999111L;

    final ExpireLockLeasesUseCase expireLockLeasesUseCase;
    final SchedulerLock lock;

    @Value("${workflow.lock.lease-scan-interval-ms:60000}")
    long scanIntervalMs;

    @org.springframework.beans.factory.annotation.Value("${" + BACKGROUND_PROPERTY + ":true}")
    boolean background = true;

    private volatile boolean running = true;
    private Thread thread;
    private final java.util.concurrent.CountDownLatch stopping = new java.util.concurrent.CountDownLatch(1);

    private io.mateu.workflow.infra.out.async.ShutdownGrace shutdownGrace = new io.mateu.workflow.infra.out.async.ShutdownGrace(10_000);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void shutdownGrace(io.mateu.workflow.infra.out.async.ShutdownGrace shutdownGrace) {
        this.shutdownGrace = shutdownGrace;
    }

    @PostConstruct
    public void start() {
        if (!background) {
            return;
        }
        thread = new Thread(() -> {
            try {
                while (running) {
                    try {
                        runOnce();
                    } catch (Throwable e) {
                        if (running) {
                            log.error("Error reaping expired lock leases", e);
                        }
                    }
                    if (running) {
                        stopping.await(scanIntervalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "workflow-lock-lease-reaper");
        thread.setDaemon(true);
        thread.start();
    }

    /** One reaping pass under the cluster-wide lock (reports zero: the use case logs what it reaped). */
    @Override
    public int runOnce() {
        lock.runExclusively(LOCK_ID, expireLockLeasesUseCase::handle);
        return 0;
    }

    @PreDestroy
    public void stop() {
        running = false;
        stopping.countDown();
        if (thread != null) {
            // Not interrupted: on MongoDB the tasks of a process it admits run on this thread, and a pass cut short
            // leaves its turn taken, with no node reaping leases until it runs out.
            shutdownGrace.await(log, thread);
        }
    }
}
