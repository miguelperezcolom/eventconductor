package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The database going away between the end of a child process and the answer to its parent: while armed, the save
 * that ends step {@code stepId} with {@code status} fails, once; or, armed with {@link #armRead}, the read of that
 * step by its id. The memory store needs the latter: its steps are moved in place, before the save. Everything else
 * goes through.
 */
@TestConfiguration
public class LostParentAnswer {

    private static volatile String stepId;
    private static volatile StepExecutionStatus status;
    private static volatile String readOf;
    private static final AtomicInteger failures = new AtomicInteger();

    public static void arm(String step, StepExecutionStatus ending) {
        failures.set(0);
        status = ending;
        stepId = step;
    }

    /** Fails the next read of an execution of {@code step} by its id. */
    public static void armRead(String step) {
        failures.set(0);
        readOf = step;
    }

    public static void disarm() {
        readOf = null;
        stepId = null;
    }

    public static int failures() {
        return failures.get();
    }

    @Bean
    static BeanPostProcessor lostParentAnswerProxy() {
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
                                    && args[0] instanceof StepExecution execution && step.equals(execution.getStepId())
                                    && execution.getStatus() == status) {
                                stepId = null;
                                failures.incrementAndGet();
                                throw new DataAccessResourceFailureException("the database went away");
                            }
                            try {
                                var result = method.invoke(real, args);
                                var read = readOf;
                                if (read != null && "findById".equals(method.getName())
                                        && result instanceof Optional<?> found
                                        && found.orElse(null) instanceof StepExecution execution
                                        && read.equals(execution.getStepId())) {
                                    readOf = null;
                                    failures.incrementAndGet();
                                    throw new DataAccessResourceFailureException("the database went away");
                                }
                                return result;
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };
    }
}
