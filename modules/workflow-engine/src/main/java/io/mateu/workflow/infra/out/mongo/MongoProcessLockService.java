package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.ProcessLockService;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * The per-process lock in Mongo mode: a {@link MongoMutex} on {@code ec_process_lock}, so two threads of
 * one node and two nodes sharing the database never drive the same process at once. The lease outlives any
 * single step-over ({@code workflow.mongo.process-lock-lease-seconds}); a node that dies holding a process
 * gives it up when the lease runs out. Waits as long as the JPA and memory locks do.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@Slf4j
public class MongoProcessLockService implements ProcessLockService {

    static final String COLLECTION = "ec_process_lock";

    final MongoTemplate mongo;
    MongoMutex mutex;

    @Value("${workflow.process-lock-timeout-seconds:10}")
    int lockTimeoutSeconds = 10;

    @Value("${workflow.mongo.process-lock-lease-seconds:300}")
    int leaseSeconds = 300;

    public MongoProcessLockService(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @PostConstruct
    void init() {
        mutex = new MongoMutex(mongo, COLLECTION, leaseSeconds * 1000L);
    }

    /** The stores, whose identity maps an action that failed leaves with changes the database does not have. */
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<MongoProcessRepository> processes;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<MongoStepExecutionRepository> steps;

    /**
     * An action moves its process and steps in place and stores them one by one. When it fails half way, some of the
     * instances in hand say what was never written: a step read as COMPLETED here and PENDING in the database, whose
     * answer, made again, was then taken for a repeated one. Rolled back by hand, as JPA's transaction does it.
     */
    private void forgetWhatWasNotStored(String processId) {
        if (processes != null) {
            processes.ifAvailable(store -> store.identities.forget(java.util.List.of(processId)));
        }
        if (steps != null) {
            steps.ifAvailable(store -> store.identities.forgetIf(step -> processId.equals(step.getProcessId())));
        }
    }

    /** Runs the action holding all of these processes; false, without running it, when any of them is in use now. */
    boolean runIfFree(java.util.Collection<String> processIds, java.util.function.BooleanSupplier action) {
        // One order for everybody who takes several, though nobody waits here.
        var ids = new java.util.ArrayDeque<>(new java.util.TreeSet<>(processIds));
        return runIfFree(ids, action);
    }

    private boolean runIfFree(java.util.Deque<String> ids, java.util.function.BooleanSupplier action) {
        var id = ids.poll();
        if (id == null) {
            return action.getAsBoolean();
        }
        var held = mutex.tryWith(id, 0, TimeUnit.SECONDS, () -> runIfFree(ids, action));
        return held != null && held.value();
    }

    @Override
    public boolean runExclusively(String processId, Runnable action) {
        var held = mutex.tryWith(processId, lockTimeoutSeconds, TimeUnit.SECONDS, () -> {
            try {
                action.run();
            } catch (Throwable e) {
                forgetWhatWasNotStored(processId);
                throw e;
            }
            return Boolean.TRUE;
        });
        if (held == null) {
            log.warn("Could not obtain exclusive access to process {} within {}s", processId, lockTimeoutSeconds);
            return false;
        }
        return true;
    }
}
