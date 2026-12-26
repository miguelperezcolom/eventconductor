package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.infra.in.scheduler.SchedulerLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * {@link SchedulerLock} on MongoDB: a lease document per job in {@code ec_scheduler_lock}, so that of the nodes
 * sharing the database one runs each pass. {@link MongoMutex} renews the lease while the pass works — a page of a
 * batch operation may take longer than any lease worth waiting for — and it runs out by itself when the node dies.
 */
@Component
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoSchedulerLock implements SchedulerLock {

    static final long LEASE_MS = 60_000;

    private final MongoMutex mutex;

    @Autowired
    public MongoSchedulerLock(MongoTemplate mongo) {
        this(mongo, LEASE_MS);
    }

    MongoSchedulerLock(MongoTemplate mongo, long leaseMs) {
        this.mutex = new MongoMutex(mongo, "ec_scheduler_lock", leaseMs);
    }

    @Override
    public boolean runExclusively(long lockId, Runnable work) {
        return mutex.tryWith("job-" + lockId, 0, TimeUnit.MILLISECONDS, () -> {
            work.run();
            return Boolean.TRUE;
        }) != null;
    }
}
