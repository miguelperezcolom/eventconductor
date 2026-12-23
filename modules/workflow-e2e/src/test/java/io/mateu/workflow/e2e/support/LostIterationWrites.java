package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.StepExecution;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The database going away in the middle of writing a container's runs: while armed, the {@code failAt}-th save of a
 * new iteration of step {@code stepId} fails, once, as a database that went away fails it. Everything else is saved.
 */
@TestConfiguration
public class LostIterationWrites {

    private static volatile String stepId;
    private static volatile int failAt;
    private static final AtomicInteger seen = new AtomicInteger();
    private static final AtomicInteger failures = new AtomicInteger();

    /** Fails the {@code nth} save of a new iteration of {@code step}, once. */
    public static void arm(String step, int nth) {
        seen.set(0);
        failures.set(0);
        failAt = nth;
        stepId = step;
    }

    public static void disarm() {
        stepId = null;
    }

    public static int failures() {
        return failures.get();
    }

    @Bean
    static BeanPostProcessor lostIterationWritesProxy() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                if (!(bean instanceof StepExecutionRepository real)) {
                    return bean;
                }
                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{StepExecutionRepository.class},
                        (proxy, method, args) -> {
                            var step = stepId;
                            if (step != null && "save".equals(method.getName()) && args != null && args.length == 1
                                    && args[0] instanceof StepExecution execution && execution.isIteration()
                                    && step.equals(execution.getStepId())
                                    && execution.getStatus() == io.mateu.workflow.domain.aggregates.StepExecutionStatus.CREATED
                                    && seen.incrementAndGet() == failAt && failures.get() == 0) {
                                failures.incrementAndGet();
                                stepId = null;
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
