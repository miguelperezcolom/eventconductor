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

    @Override
    public boolean runExclusively(String processId, Runnable action) {
        var held = mutex.tryWith(processId, lockTimeoutSeconds, TimeUnit.SECONDS, () -> {
            action.run();
            return Boolean.TRUE;
        });
        if (held == null) {
            log.warn("Could not obtain exclusive access to process {} within {}s", processId, lockTimeoutSeconds);
            return false;
        }
        return true;
    }
}
