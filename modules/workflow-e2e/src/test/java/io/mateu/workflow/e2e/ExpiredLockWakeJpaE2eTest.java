package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.lock.ExpireLockLeasesUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A lock whose lease expired is handed to its next waiter and that waiter is woken together, or not at all.
 * The hand-over used to commit by itself: a database that went away before the wake left the waiter holding a
 * lock it did not know it had. It was out of the queue, so no later release or expiry admitted it again, and
 * the next expiry only gave its lock to somebody else.
 */
@org.springframework.context.annotation.Import(ExpiredLockWakeJpaE2eTest.FailingOutbox.class)
class ExpiredLockWakeJpaE2eTest extends AbstractJpaE2eTest {

    /** Set on the thread that wakes: its outbox writes fail, as if the database went away. */
    static final ThreadLocal<Boolean> DATABASE_GONE = ThreadLocal.withInitial(() -> false);

    @TestConfiguration
    static class FailingOutbox {
        @Bean
        static BeanPostProcessor failingOutboxWrites() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof OutboxMessageEntityRepository real)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[]{OutboxMessageEntityRepository.class}, (proxy, method, args) -> {
                                if (DATABASE_GONE.get() && "saveAll".equals(method.getName())
                                        && ((Iterable<?>) args[0]).iterator().hasNext()) {
                                    throw new DataAccessResourceFailureException("the database went away");
                                }
                                try {
                                    return method.invoke(real, args);
                                } catch (InvocationTargetException e) {
                                    throw e.getCause();
                                }
                            });
                }
            };
        }
    }

    @Autowired ExpireLockLeasesUseCase expireLockLeases;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void databaseBack() {
        DATABASE_GONE.remove();
    }

    @Test
    void aStepWaitingForTheLockIsWokenOnceTheDatabaseIsBack() {
        worker.on("work", TestWorker.deferForever());
        hold("lock-serialization", "wake-A", "BK-1", "work");
        createProcess("lock-serialization", "wake-B", new Variable("bookingId", "BK-1"));
        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step("wake-B", "lock").getStatus()).isEqualTo(StepExecutionStatus.WAITING_ON_LOCK));

        expireLeasesWhileTheDatabaseGoesAway();
        expireLockLeases.handle();

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step("wake-B", "work").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }

    @Test
    void aProcessWaitingForItsProcessLockIsWokenOnceTheDatabaseIsBack() {
        worker.on("pwork", TestWorker.deferForever());
        hold("process-lock-serialization", "wake-C", "BK-2", "pwork");
        createProcess("process-lock-serialization", "wake-D", new Variable("bookingId", "BK-2"));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(waiters()).isEqualTo(1));

        expireLeasesWhileTheDatabaseGoesAway();
        expireLockLeases.handle();

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step("wake-D", "pwork").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }

    /** One waiter that cannot be woken now does not keep the others waiting. */
    @Test
    void everyExpiredLockIsTriedInTheSamePass() {
        worker.on("work", TestWorker.deferForever());
        for (var key : new String[]{"BK-3", "BK-4"}) {
            hold("lock-serialization", "wake-holder-" + key, key, "work");
            createProcess("lock-serialization", "wake-waiter-" + key, new Variable("bookingId", key));
        }
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(waiters()).isEqualTo(2));

        expireLeasesWhileTheDatabaseGoesAway();
        expireLockLeases.handle();

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(step("wake-waiter-BK-3", "work").getStatus()).isEqualTo(StepExecutionStatus.PENDING);
            assertThat(step("wake-waiter-BK-4", "work").getStatus()).isEqualTo(StepExecutionStatus.PENDING);
        });
    }

    private void hold(String definition, String businessKey, String bookingId, String workStep) {
        createProcess(definition, businessKey, new Variable("bookingId", bookingId));
        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step(businessKey, workStep).getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }

    /** The holders end without letting their locks go, which is when a lease takes them away. */
    private void expireLeasesWhileTheDatabaseGoesAway() {
        jdbc.query("SELECT holder_process_id FROM process_lock", (rs, i) -> rs.getString(1)).forEach(holder ->
                processRepository.save(processRepository.findById(holder).orElseThrow().withStatus(ProcessStatus.CANCELLED)));
        jdbc.update("UPDATE process_lock SET lease_deadline_at = ?", Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)));
        DATABASE_GONE.set(true);
        try {
            expireLockLeases.handle();
        } catch (RuntimeException e) {
            // What the reaper logs before its next pass.
        } finally {
            DATABASE_GONE.set(false);
        }
    }

    private int waiters() {
        return jdbc.queryForObject("SELECT count(*) FROM process_lock_waiter", Integer.class);
    }
}
