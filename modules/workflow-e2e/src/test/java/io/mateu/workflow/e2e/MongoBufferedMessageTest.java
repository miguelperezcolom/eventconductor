package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.BufferedMessageRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A step takes a kept message and is stored in two writes: one connection cut between the two loses neither. */
class MongoBufferedMessageTest {

    static String database;
    static ConfigurableApplicationContext node;
    static final AtomicReference<Runnable> beforeTake = new AtomicReference<>();
    static final AtomicReference<Runnable> afterTake = new AtomicReference<>();

    /** Tells when the engine takes a message; the fault itself is the server's. */
    @Configuration(proxyBeanMethods = false)
    static class Moments {
        @Bean
        static BeanPostProcessor moments() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof BufferedMessageRepository)) {
                        return bean;
                    }
                    return Proxy.newProxyInstance(bean.getClass().getClassLoader(), new Class<?>[]{BufferedMessageRepository.class}, (p, method, args) -> {
                        if ("claim".equals(method.getName())) {
                            run(beforeTake);
                        }
                        try {
                            var result = method.invoke(bean, args);
                            if ("claim".equals(method.getName()) && Boolean.TRUE.equals(result)) {
                                run(afterTake);
                            }
                            return result;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
                }
            };
        }

        private static void run(AtomicReference<Runnable> once) {
            var action = once.getAndSet(null);
            if (action != null) {
                action.run();
            }
        }
    }

    @BeforeAll
    static void up() {
        database = MongoNodes.freshDatabase();
        node = MongoNodes.node("alive", database, Moments.class, "--workflow.mongo.outbox.inline-grace-ms=1000",
                "--workflow.mongo.outbox.claim-lease-ms=1000");
    }

    @AfterAll
    static void down() {
        MongoNodes.mend();
        node.close();
    }

    private static long kept(String key) {
        return MongoNodes.database(database).getCollection("ec_buffered_message")
                .countDocuments(new org.bson.Document("json", new org.bson.Document("$regex", "\"" + key + "\"")));
    }

    private void aMessageAndThenItsWait(String key, int cuts) {
        node.getBean(ProcessUpstreamEventUseCase.class).handle(new ProcessUpstreamEventCommand(
                new MessageReceived("deposit-paid", key, List.of(new Variable("paymentId", "P-1")))));
        assertThat(kept(key)).isEqualTo(1);
        try {
            MongoNodes.start(node, "message-buffered", key);
        } catch (RuntimeException theCut) {
            // the relay goes on from the outbox
        }
        // The server may strike two commands that arrive together with a fault meant for one.
        assertThat(MongoNodes.mend()).as("cuts").isBetween(cuts, 2 * cuts);
        try {
            await().atMost(Duration.ofSeconds(20)).until(() ->
                    MongoNodes.process(node, key).getStatus() == ProcessStatus.COMPLETED);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError("20 s later the wait is " + MongoNodes.step(node, key, "wait").getStatus()
                    + " and the store keeps " + kept(key) + " messages");
        }
        // It goes once everything the wait set in motion is over, the end of the process included.
        await().atMost(Duration.ofSeconds(20)).until(() -> kept(key) == 0);
    }

    @Test
    void controlWithoutACut() {
        aMessageAndThenItsWait("buf-0", 0);
    }

    @Test
    void controlACutInTheTakeItself() {
        beforeTake.set(() -> MongoNodes.cut("alive", database, "ec_buffered_message", 1, "update"));
        aMessageAndThenItsWait("buf-1", 1);
    }

    @Test
    void aCutRightAfterTheTakeDoesNotLoseTheMessage() {
        afterTake.set(() -> MongoNodes.cut("alive", database, "ec_process", 1, "update"));
        aMessageAndThenItsWait("buf-2", 1);
    }
}
