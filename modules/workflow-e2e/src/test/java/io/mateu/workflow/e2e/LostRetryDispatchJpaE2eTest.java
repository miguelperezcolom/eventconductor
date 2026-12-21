package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntity;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A due retry is released and dispatched together or not at all. Found by the chaos smoke (embedded-postgres,
 * seed 15509): the release of a step whose backoff had elapsed (AWAITING_RETRY to CREATED, no deadline) was
 * committed by itself. The database went away before the step-over that dispatches it, and nothing looks for
 * a CREATED step: no deadline scan, no outbox row, no event. The process stayed RUNNING forever.
 */
@org.springframework.context.annotation.Import(LostRetryDispatchJpaE2eTest.FailingOutbox.class)
class LostRetryDispatchJpaE2eTest extends AbstractJpaE2eTest {

    /** While set, an outbox write carrying a step's dispatch fails, as if the database went away. */
    static volatile boolean failDispatches;
    static final AtomicInteger failures = new AtomicInteger();

    @TestConfiguration
    static class FailingOutbox {
        @Bean
        static BeanPostProcessor failingDispatchWrites() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof OutboxMessageEntityRepository real)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[]{OutboxMessageEntityRepository.class}, (proxy, method, args) -> {
                                if (failDispatches && "saveAll".equals(method.getName())) {
                                    for (var row : (Iterable<?>) args[0]) {
                                        var type = ((OutboxMessageEntity) row).getMessageType();
                                        if (type != null && type.endsWith("TaskExecutionRequested")) {
                                            failures.incrementAndGet();
                                            throw new DataAccessResourceFailureException("the database went away");
                                        }
                                    }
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
        var behavior = TestWorker.failThenSucceed(1);
        worker.on("flaky", (request, callback, invocation) -> {
            failDispatches = invocation == 1;
            behavior.run(request, callback, invocation);
        });

        createProcess("retry", "lost-retry-1");
        await().atMost(TIMEOUT).until(() -> failures.get() >= 1);
        failDispatches = false;

        awaitStatus("lost-retry-1", ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("flaky")).as("one attempt and one retry").isEqualTo(2);
        assertThat(step("lost-retry-1", "flaky").getAttemptCount()).as("the fault burned no attempt").isEqualTo(1);
    }
}
