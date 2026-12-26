package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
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
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** The purge checks a process and deletes it; meanwhile an operator retries it on another node. One of the two happens, not both. */
class MongoPurgeRaceTest {

    static ConfigurableApplicationContext a;
    static ConfigurableApplicationContext b;
    static final AtomicReference<Runnable> beforeTheDelete = new AtomicReference<>();

    @Configuration(proxyBeanMethods = false)
    static class Moment {
        @Bean
        static BeanPostProcessor moment() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof StepExecutionRepository)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(bean.getClass().getClassLoader(), new Class<?>[]{StepExecutionRepository.class}, (p, method, args) -> {
                        var action = method.getName().equals("deleteAllById") ? beforeTheDelete.getAndSet(null) : null;
                        if (action != null) {
                            action.run();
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
        a = MongoNodes.node("a", database, Moment.class, "--workflow.processes.retention=P30D");
        b = MongoNodes.node("b", database, null, "--workflow.processes.retention=P30D", "--workflow.process-lock-timeout-seconds=1");
    }

    @AfterAll
    static void down() {
        a.close();
        b.close();
    }

    private String failed(String key) {
        MongoNodes.worker(a).on("s2", TestWorker.fail());
        MongoNodes.start(a, "sequential-3", key);
        assertThat(MongoNodes.process(b, key).getStatus()).isEqualTo(ProcessStatus.ERROR);
        MongoNodes.worker(b).on("s2", TestWorker.deferForever()); // at a worker, in the retry
        return MongoNodes.process(b, key).id();
    }

    private static void retry(String id) {
        b.getBean(RetryProcessUseCase.class).handle(new RetryProcessCommand(id));
    }

    private static void purge() {
        a.getBean(io.mateu.workflow.application.services.ProcessRetentionService.class).purgeDue(LocalDateTime.now().plusDays(400));
    }

    private static long tasksOf(String id) {
        return MongoNodes.worker(b).received().stream().filter(t -> t.processId().equals(id)).count();
    }

    @Test
    void aProcessRetriedBeforeThePurgeStays() {
        var id = failed("purge-0");
        retry(id);
        purge();
        assertThat(tasksOf(id)).isEqualTo(1);
        assertThat(b.getBean(ProcessRepository.class).findById(id)).isPresent();
    }

    @Test
    void aRetryDuringThePurgeIsRefusedAndSendsNothing() {
        var id = failed("purge-1");
        var refused = new AtomicReference<RuntimeException>();
        beforeTheDelete.set(() -> {
            try {
                retry(id);
            } catch (RuntimeException e) {
                refused.set(e);
            }
        });
        purge();
        assertThat(beforeTheDelete.get()).isNull();
        assertThat(refused.get()).isInstanceOf(io.mateu.workflow.application.out.ConcurrentProcessAccessException.class);
        assertThat(tasksOf(id)).as("tasks of a process that is gone").isZero();
        assertThat(b.getBean(ProcessRepository.class).findById(id)).isEmpty();
    }
}
