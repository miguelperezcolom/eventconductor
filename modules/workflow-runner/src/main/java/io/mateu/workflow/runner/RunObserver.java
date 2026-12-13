package io.mateu.workflow.runner;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.springframework.beans.factory.config.BeanPostProcessor;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Sees every step transition and engine log line of a run without the engine knowing: it wraps the engine's
 * {@link StepExecutionRepository} and {@link LogMessageRepository}, through which every one of them is stored, and
 * tells its {@link RunListener}s — synchronously, on the thread that stored it, before the engine goes on.
 *
 * <p>Statuses are compared with what this observer saw last, not with what the store holds: the in-memory store
 * keeps the very instance the engine mutates, so by the time it is saved again the "previous" one already changed.
 */
final class RunObserver implements BeanPostProcessor {

    private final List<RunListener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, StepExecutionStatus> lastStatus = new ConcurrentHashMap<>();
    private final Map<String, Long> firstSeen = new ConcurrentHashMap<>();
    private volatile StepExecutionRepository executions;

    void listen(RunListener listener) {
        listeners.add(listener);
    }

    List<RunListener> listeners() {
        return listeners;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof StepExecutionRepository repository && !Proxy.isProxyClass(bean.getClass())) {
            executions = repository;
            return wrap(StepExecutionRepository.class, repository, "save", argument -> {
                if (argument instanceof StepExecution execution) {
                    stored(execution);
                }
            });
        }
        if (bean instanceof LogMessageRepository repository && !Proxy.isProxyClass(bean.getClass())) {
            return wrap(LogMessageRepository.class, repository, "save", argument -> {
                if (argument instanceof LogMessage message) {
                    listeners.forEach(listener -> listener.logged(message));
                }
            });
        }
        return bean;
    }

    /** {@code delegate} behind a proxy of {@code type} that hands the argument of each {@code method} call to {@code after}. */
    private static <T> T wrap(Class<T> type, T delegate, String method, java.util.function.Consumer<Object> after) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, called, args) -> {
            Object result;
            try {
                result = called.invoke(delegate, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (method.equals(called.getName()) && args != null && args.length == 1) {
                after.accept(args[0]);
            }
            return result;
        }));
    }

    void stored(StepExecution execution) {
        if (execution.getId() == null || execution.getStatus() == null) {
            return;
        }
        changedBefore(execution);
        changed(execution);
    }

    /**
     * The engine may store a step's successors before the step itself: completing a USER_TASK activates what
     * follows it, and only then saves the task. The in-memory store holds the instances the engine mutates, so a
     * step it already changed but has not saved yet shows there: told first, a run reads in the order it happened
     * (the task completed, then the steps after it ran) and not "END, then the task completed".
     */
    private void changedBefore(StepExecution execution) {
        var store = executions;
        if (store == null || execution.getProcessId() == null) {
            return;
        }
        try {
            for (var other : store.findByProcessId(execution.getProcessId())) {
                if (other != execution && other.getId() != null && !other.getId().equals(execution.getId())
                        && other.getStatus() != null && lastStatus.containsKey(other.getId())
                        && lastStatus.get(other.getId()) != other.getStatus()) {
                    changed(other);
                }
            }
        } catch (RuntimeException notNow) {
            // only the order of the lines is at stake
        }
    }

    private void changed(StepExecution execution) {
        var now = System.nanoTime();
        var started = firstSeen.putIfAbsent(execution.getId(), now);
        var previous = lastStatus.put(execution.getId(), execution.getStatus());
        if (previous == execution.getStatus()) {
            return;
        }
        var elapsed = Duration.ofNanos(started == null ? 0 : now - started);
        listeners.forEach(listener -> listener.stepChanged(execution, previous, elapsed));
    }

    void clockMoved(java.time.LocalDateTime from, java.time.LocalDateTime to) {
        listeners.forEach(listener -> listener.clockMoved(from, to));
    }
}
