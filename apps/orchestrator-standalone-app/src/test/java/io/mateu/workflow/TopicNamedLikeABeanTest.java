package io.mateu.workflow;

import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.MessagePublisher;
import io.mateu.workflow.dtos.events.integration.ExternalEventRequested;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.worker.events.EventSink;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.stream.binder.test.OutputDestination;
import org.springframework.cloud.stream.binder.test.TestChannelBinderConfiguration;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.messaging.MessageChannel;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Whoever writes a workflow names its topics, and does not know the beans of the application: one called like a
 * console page ({@code messages}, {@code processes}, {@code schedules}…) is a topic like any other.
 */
@SpringBootTest(properties = {"workflow.mode=kafka", "workflow.events.destinations.crm.topic=processes"})
@Import(TestChannelBinderConfiguration.class)
class TopicNamedLikeABeanTest {

    @Autowired ApplicationContext context;
    @Autowired OutputDestination topics;
    @Autowired EventSink events;
    @Autowired DownstreamEventPublisher tasks;
    @Autowired MessagePublisher messages;
    @Autowired StreamOperations streams;

    @Test
    void thePremise() {
        for (var name : List.of("messages", "processes", "schedules", "incidents")) {
            assertThat(context.containsBean(name)).as(name).isTrue();
            assertThat(context.isTypeMatch(name, MessageChannel.class)).as(name).isFalse();
        }
    }

    @Test
    void aPublishEventStep() throws Exception {
        events.send(new ExternalEventRequested("se-1", "crm", "com.acme.placed", "O-1", null, "{\"a\":1}", "p-1", "wd",
                "publish", null, "2026-12-25T10:00:00Z"), null);

        assertThat(received("processes")).contains("\"a\":1");
    }

    @Test
    void theTasksOfAnActionStep() {
        tasks.publish(new TaskExecutionRequested("task-1", "p-1", "wd", "step", "do-it", List.of()), "schedules");

        assertThat(received("schedules")).contains("task-1");
    }

    @Test
    void theEnginesOwnMessagesBetweenShards() {
        messages.publish(new MessageReceived("paid", "O-1", List.of(), null, null));

        assertThat(received("messages")).contains("paid");
    }

    /** The bridge keeps ten channels and forgets the rest, with their properties. */
    @Test
    void afterManyOtherTopicsAndFromManyThreadsItIsStillThatTopic() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            var sends = IntStream.range(0, 200).<Callable<Boolean>>mapToObj(i ->
                    () -> streams.send(i % 2 == 0 ? "incidents" : "other-" + i % 40, "{\"n\":" + i + "}")).toList();
            for (var sent : pool.invokeAll(sends)) {
                assertThat(sent.get()).isTrue();
            }
        }

        for (int i = 0; i < 100; i++) {
            assertThat(received("incidents")).contains("\"n\"");
        }
    }

    @Test
    void sentToAsABindingItHasToBeDeclared() {
        assertThat(streams.sendToBinding("downstream", "{\"n\":1}")).isTrue();
        assertThat(received("downstream")).contains("\"n\":1");

        assertThatThrownBy(() -> streams.sendToBinding("incident", "{}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> streams.sendToBinding("dataSource", "{}")).isInstanceOf(IllegalArgumentException.class);
    }

    private String received(String topic) {
        var message = topics.receive(5000, topic);
        assertThat(message).as("a record on " + topic).isNotNull();
        return new String(message.getPayload(), StandardCharsets.UTF_8);
    }
}
