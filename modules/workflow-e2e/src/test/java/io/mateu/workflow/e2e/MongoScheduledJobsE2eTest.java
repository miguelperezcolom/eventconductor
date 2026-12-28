package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.scheduler.SchedulerLock;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.TestPropertySource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The jobs the engine runs in the background, on MongoDB: the ones JPA mode has must run here too, or what they
 * rescue there is stuck here. Only with {@code -De2e.persistence=mongo}: a memory store ends with its one node.
 */
@EnabledIfSystemProperty(named = "e2e.persistence", matches = "mongo")
@TestPropertySource(properties = {"workflow.lock.lease-ms=2000", "workflow.lock.lease-scan-interval-ms=200",
        "workflow.stalled-step-after-ms=100", "workflow.stalled-step-scan-interval-ms=200",
        "workflow.stalled-process-after-ms=100", "workflow.stalled-process-scan-interval-ms=200"})
@org.springframework.context.annotation.Import(MongoScheduledJobsE2eTest.Probes.class)
class MongoScheduledJobsE2eTest extends AbstractE2eTest {

    static final Duration TIMEOUT = Duration.ofSeconds(15);

    /** While set, the write that wakes a step waiting for a lock fails, as if the database went away. */
    static volatile boolean failWakes;
    static final AtomicInteger failedWakes = new AtomicInteger();
    static final AtomicLong stalledSteps = new AtomicLong(-1);
    static final AtomicLong stalledProcesses = new AtomicLong(-1);

    @TestConfiguration
    static class Probes {
        @Bean
        static BeanPostProcessor probes() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (bean instanceof StepExecutionRepository store) {
                        return proxy(bean, StepExecutionRepository.class, (method, args) -> {
                            if (failWakes && "save".equals(method) && args[0] instanceof StepExecution step
                                    && "lock".equals(step.getStepId()) && step.getStatus() == StepExecutionStatus.COMPLETED) {
                                failedWakes.incrementAndGet();
                                store.forget(java.util.List.of(step.id())); // as the store does when a write fails
                                throw new DataAccessResourceFailureException("the database went away");
                            }
                        });
                    }
                    if (bean instanceof WorkflowMetrics) {
                        return proxy(bean, WorkflowMetrics.class, (method, args) -> {
                            if ("stalledStepsObserved".equals(method)) {
                                stalledSteps.set((long) args[0]);
                            } else if ("stalledProcessesObserved".equals(method)) {
                                stalledProcesses.set((long) args[0]);
                            }
                        });
                    }
                    return bean;
                }
            };
        }

        private static Object proxy(Object real, Class<?> port, java.util.function.BiConsumer<String, Object[]> before) {
            return Proxy.newProxyInstance(port.getClassLoader(), new Class<?>[]{port}, (proxy, method, args) -> {
                before.accept(method.getName(), args);
                try {
                    return method.invoke(real, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            });
        }
    }

    @Autowired ApplicationContext context;

    @AfterEach
    void databaseBack() {
        failWakes = false;
        failedWakes.set(0);
    }

    /** Its process ended and the lock was not let go: nobody else will, and somebody is waiting for it. */
    private void endsWithoutReleasing(String businessKey) {
        processRepository.save(process(businessKey).withStatus(ProcessStatus.CANCELLED));
    }

    @Test
    void anExpiredLockIsPassedOnToTheStepWaitingForIt() {
        worker.on("work", TestWorker.deferForever());
        createProcess("lock-serialization", "mongo-lock-A", new Variable("bookingId", "BK-1"));
        createProcess("lock-serialization", "mongo-lock-B", new Variable("bookingId", "BK-1"));
        assertThat(step("mongo-lock-B", "lock").getStatus()).isEqualTo(StepExecutionStatus.WAITING_ON_LOCK);
        endsWithoutReleasing("mongo-lock-A");

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step("mongo-lock-B", "work").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }

    @Test
    void anExpiredProcessLockIsPassedOnToTheProcessWaitingForIt() {
        worker.on("pwork", TestWorker.deferForever());
        createProcess("process-lock-serialization", "mongo-lock-C", new Variable("bookingId", "BK-2"));
        createProcess("process-lock-serialization", "mongo-lock-D", new Variable("bookingId", "BK-2"));
        endsWithoutReleasing("mongo-lock-C");

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step("mongo-lock-D", "pwork").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }

    /** With no transaction around the two, the hand-over is stored and the wake is not: a later pass wakes. */
    @Test
    void aWaiterWhoseWakeWasLostIsWokenByALaterPass() {
        worker.on("work", TestWorker.deferForever());
        createProcess("lock-serialization", "mongo-lock-E", new Variable("bookingId", "BK-3"));
        createProcess("lock-serialization", "mongo-lock-F", new Variable("bookingId", "BK-3"));
        failWakes = true;
        endsWithoutReleasing("mongo-lock-E");
        await().atMost(TIMEOUT).until(() -> failedWakes.get() >= 1);
        failWakes = false;

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step("mongo-lock-F", "work").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
    }

    /** The same for a lock given back by its holder, not only for one that expired. */
    @Test
    void aWaiterWhoseWakeWasLostWhenTheHolderReleasedIsWokenToo() {
        worker.on("work", TestWorker.deferForever());
        createProcess("lock-serialization", "mongo-lock-G", new Variable("bookingId", "BK-4"));
        createProcess("lock-serialization", "mongo-lock-H", new Variable("bookingId", "BK-4"));
        failWakes = true;
        try {
            cancelProcessUseCase.handle(new io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand(
                    process("mongo-lock-G").getId()));
        } catch (RuntimeException e) {
            // The database went away in the middle of it.
        }
        await().atMost(TIMEOUT).until(() -> failedWakes.get() >= 1);
        failWakes = false;

        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step("mongo-lock-H", "work").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
        assertThat(process("mongo-lock-G").getStatus()).isEqualTo(ProcessStatus.CANCELLED);
    }

    @Test
    void theStalledWatchesReport() {
        worker.on("s1", TestWorker.deferForever());
        createProcess("sequential-3", "mongo-stalled");

        await().atMost(TIMEOUT).untilAsserted(() -> {
            assertThat(stalledSteps.get()).as("steps waiting for a worker with no deadline").isPositive();
            assertThat(stalledProcesses.get()).as("the process watch ran").isNotNegative();
        });
    }

    /** The jobs with no bean of their own here, and what does their work instead. */
    static final java.util.Map<String, String> NOT_ON_MONGO = java.util.Map.of(
            "TimeoutScheduler", "InMemoryTimeoutScheduler",
            "CronStartScheduler", "MongoCronStartScheduler",
            "InMemoryCronStartScheduler", "MongoCronStartScheduler",
            "HttpTaskMaintenance", "only with workflow.workers.http.enabled, in every mode",
            "WaitingEventsPass", "only in kafka mode, over the outbox table",
            "AnalyticsRollupProjector", "jpa only, documented");

    /** Every scheduled job in the engine's classes runs here or says above why not: a new one has to choose. */
    @Test
    void everyJobOfTheEngineRunsHereOrSaysWhyNot() throws Exception {
        var jobs = new java.util.TreeSet<String>();
        var resolver = new org.springframework.core.io.support.PathMatchingResourcePatternResolver();
        for (var resource : resolver.getResources("classpath*:io/mateu/workflow/infra/**/*.class")) {
            var path = resource.getURL().toString();
            var type = Class.forName(path.substring(path.lastIndexOf("io/mateu/workflow/infra"), path.length() - 6)
                    .replace('/', '.'), false, getClass().getClassLoader());
            if (SchedulerPass.class.isAssignableFrom(type) && !type.isInterface()) {
                jobs.add(type.getSimpleName());
            }
        }
        var running = context.getBeansOfType(SchedulerPass.class).values().stream()
                .map(pass -> org.springframework.util.ClassUtils.getUserClass(pass).getSimpleName()).toList();
        assertThat(jobs).contains("LockLeaseReaper", "AnalyticsRollupProjector");
        jobs.removeAll(NOT_ON_MONGO.keySet());
        assertThat(running).containsAll(jobs);

        // Not passes, so not found above.
        assertThat(context.getBeansOfType(io.mateu.workflow.infra.in.scheduler.StalledWorkWatch.class)).hasSize(1);
        assertThat(context.getBeansOfType(SchedulerLock.class))
                .as("the batch runner and the purge run on one node at a time").hasSize(1);
    }
}
