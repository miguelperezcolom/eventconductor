package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * {@link LostRetryDispatchJpaE2eTest} on MongoDB, which has no transaction to put the release of a due retry and
 * its dispatch in: they must be one write of the step's document. Only with {@code -De2e.persistence=mongo}; a
 * memory store does not go away and come back.
 */
@EnabledIfSystemProperty(named = "e2e.persistence", matches = "mongo")
@org.springframework.context.annotation.Import(LostRetryDispatchE2eTest.FailingStore.class)
class LostRetryDispatchE2eTest extends AbstractE2eTest {

    /** While set, the write that dispatches a retried step fails, as if the database went away. */
    static volatile boolean failDispatches;
    static final AtomicInteger failures = new AtomicInteger();

    @TestConfiguration
    static class FailingStore {
        @Bean
        static BeanPostProcessor failingDispatchWrites() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof StepExecutionRepository real)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[]{StepExecutionRepository.class}, (proxy, method, args) -> {
                                if (failDispatches && "save".equals(method.getName())
                                        && args[0] instanceof StepExecution step && step.getAttemptCount() > 0
                                        && step.getStatus() == StepExecutionStatus.PENDING) {
                                    failures.incrementAndGet();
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

    @AfterEach
    void databaseBack() {
        failDispatches = false;
        failures.set(0);
    }

    @Test
    void aRetryWhoseDispatchIsLostToTheDatabaseIsDispatchedOnceItIsBack() {
        worker.on("flaky", TestWorker.failThenSucceed(1));
        failDispatches = true;

        createProcess("retry", "lost-retry-mongo-1");
        await().atMost(Duration.ofSeconds(10)).until(() -> failures.get() >= 1);
        failDispatches = false;

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("lost-retry-mongo-1").getStatus()).isEqualTo(ProcessStatus.COMPLETED));
        assertThat(worker.invocationsOf("flaky")).as("one attempt and one retry").isEqualTo(2);
    }

    /** A compensation has no way in of its own: the retry check starts it itself, not the step-over. */
    @Test
    void aCompensationsRetryLostToTheDatabaseIsDispatchedOnceItIsBack() {
        worker.on("charge", TestWorker.succeed());
        worker.on("ship", TestWorker.fail());
        worker.on("refund", TestWorker.failThenSucceed(1));
        failDispatches = true;

        createProcess("compensation-retrying", "lost-retry-mongo-2");
        await().atMost(Duration.ofSeconds(10)).until(() -> failures.get() >= 1);
        failDispatches = false;

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(process("lost-retry-mongo-2").getStatus()).isEqualTo(ProcessStatus.COMPENSATED));
        assertThat(worker.invocationsOf("refund")).isEqualTo(2);
    }
}
