package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Two nodes. One dispatches a task a rate limit held back, outside the process's lock; the other cancels the process
 * between that dispatch's read and its write: the late write is refused, and the task is not sent.
 */
class MongoStaleWriteTest {

    static ConfigurableApplicationContext a;
    static ConfigurableApplicationContext b;
    static volatile String held;
    static volatile CountDownLatch reached;
    static volatile CountDownLatch go;

    /** Holds node a's dispatch right before it writes the step it read. */
    @Configuration(proxyBeanMethods = false)
    static class Pause {
        @Bean
        static BeanPostProcessor pause() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof StepExecutionRepository)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(bean.getClass().getClassLoader(), new Class<?>[]{StepExecutionRepository.class}, (p, method, args) -> {
                        if (method.getName().startsWith("save") && args[0] instanceof StepExecution step && step.getProcessId().equals(held)
                                && step.getStatus() == StepExecutionStatus.PENDING) {
                            held = null;
                            reached.countDown();
                            go.await(20, TimeUnit.SECONDS);
                        }
                        try {
                            return method.invoke(bean, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
                }
            };
        }
    }

    @BeforeAll
    static void up() {
        var database = MongoNodes.freshDatabase();
        var limits = new String[]{"--workflow.workers.rate-limits.limited.permits=1",
                "--workflow.workers.rate-limits.limited.period=PT3S", "--workflow.workers.rate-limit-interval=PT0.1S"};
        a = MongoNodes.node("a", database, Pause.class, limits);
        // b has the limit too but looks for permits once an hour: the dispatch is a's.
        b = MongoNodes.node("b", database, null, limits[0], limits[1], "--workflow.workers.rate-limit-interval=PT1H");
        MongoNodes.worker(a).on("limited", TestWorker.deferForever());
        MongoNodes.worker(b).on("limited", TestWorker.deferForever());
    }

    @AfterAll
    static void down() {
        a.close();
        b.close();
    }

    private void cancelled(String key, boolean between) throws Exception {
        reached = new CountDownLatch(1);
        go = new CountDownLatch(1);
        MongoNodes.start(a, "rate-limited", key + "-takes-the-permit");
        MongoNodes.start(a, "rate-limited", key);
        var id = MongoNodes.process(b, key).id();
        if (between) {
            held = id;
            assertThat(reached.await(15, TimeUnit.SECONDS)).isTrue();
        }
        b.getBean(CancelProcessUseCase.class).handle(new CancelProcessCommand(id));
        assertThat(MongoNodes.step(b, key, "limited").getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        go.countDown();
        Thread.sleep(6_000); // two windows
        assertThat(MongoNodes.process(b, key).getStatus()).isEqualTo(ProcessStatus.CANCELLED);
        assertThat(MongoNodes.worker(a).received().stream().filter(t -> t.processId().equals(id)).count())
                .as("tasks sent after the cancel").isZero();
        assertThat(MongoNodes.step(b, key, "limited").getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
    }

    @Test
    void controlACancelBeforeTheDispatch() throws Exception {
        cancelled("stale-0", false);
    }

    @Test
    void aCancelBetweenTheReadAndTheWriteOfADispatch() throws Exception {
        cancelled("stale-1", true);
    }
}
