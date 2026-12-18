package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntity;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessResourceFailureException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A process and its creation event are written together or not at all. Found by the pre-2.53 chaos campaign:
 * a start through the API (no surrounding transaction, unlike the upstream-event path) committed the process
 * row by itself. When the database went away before the outbox row was written, the process stayed PENDING
 * forever. Every step was CREATED, and no ProcessCreated event existed to drive it.
 */
@org.springframework.context.annotation.Import(AtomicProcessStartJpaE2eTest.FailingOutbox.class)
class AtomicProcessStartJpaE2eTest extends AbstractJpaE2eTest {

    /** Set by a test: the next outbox write carrying a ProcessCreated fails, as if the database went away. */
    static volatile boolean failProcessCreated;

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
                                if (failProcessCreated && "saveAll".equals(method.getName())) {
                                    for (var row : (Iterable<?>) args[0]) {
                                        var type = ((OutboxMessageEntity) row).getMessageType();
                                        if (type != null && type.endsWith("ProcessCreated")) {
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

    @Autowired ProcessOperationsService processes;

    @AfterEach
    void databaseBack() {
        failProcessCreated = false;
    }

    @Test
    void aStartWhoseOutboxWriteFailsLeavesNoProcessBehind() {
        failProcessCreated = true;

        assertThatThrownBy(() -> processes.start("sequential-3", "atomic-1", List.of(), AuthorizationContext.SYSTEM, null))
                .isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(processOpt("atomic-1"))
                .as("the process must not be committed without its creation event")
                .isEmpty();
    }

    @Test
    void theStartIsRetriedCleanlyOnceTheDatabaseIsBack() {
        failProcessCreated = true;
        assertThatThrownBy(() -> processes.start("sequential-3", "atomic-2", List.of(), AuthorizationContext.SYSTEM, null));

        failProcessCreated = false;
        worker.on("s1", TestWorker.succeed());
        worker.on("s2", TestWorker.succeed());
        worker.on("s3", TestWorker.succeed());
        var outcome = processes.start("sequential-3", "atomic-2", List.of(), AuthorizationContext.SYSTEM, null);

        assertThat(outcome.created()).as("a new process, not the half-written one").isTrue();
        awaitStatus("atomic-2", ProcessStatus.COMPLETED);
    }
}
