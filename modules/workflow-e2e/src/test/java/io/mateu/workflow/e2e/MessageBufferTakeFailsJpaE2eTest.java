package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.BufferedMessageRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.out.persistence.BufferedMessageEntityRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** The database fails between the take of a kept message and the end of the step it completes: both or neither. */
@Import(MessageBufferTakeFailsJpaE2eTest.Failure.class)
class MessageBufferTakeFailsJpaE2eTest extends AbstractJpaE2eTest {

    static final AtomicBoolean failAfterTheTake = new AtomicBoolean();

    @TestConfiguration
    static class Failure {
        @Bean
        static BeanPostProcessor failure() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof BufferedMessageRepository)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(bean.getClass().getClassLoader(),
                            new Class<?>[]{BufferedMessageRepository.class}, (proxy, method, args) -> {
                                try {
                                    var result = method.invoke(bean, args);
                                    if (method.getName().equals("claim") && failAfterTheTake.getAndSet(false)) {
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

    @Autowired BufferedMessageEntityRepository rows;

    @Test
    void theMessageIsStillThereForTheStepWhenItsEventIsDeliveredAgain() {
        worker.on("check", TestWorker.succeed());
        worker.on("confirm", TestWorker.succeed());
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
                new MessageReceived("deposit-paid", "buf-fails", List.of(new Variable("paymentId", "P-1")))));
        failAfterTheTake.set(true);

        createProcess("message-buffered", "buf-fails");

        awaitStatus("buf-fails", ProcessStatus.COMPLETED);
        assertThat(failAfterTheTake).isFalse();
        assertThat(process("buf-fails").getVariables())
                .contains(new io.mateu.workflow.domain.aggregates.Variable("paymentId", "P-1"));
        assertThat(rows.count()).isZero();
    }
}
