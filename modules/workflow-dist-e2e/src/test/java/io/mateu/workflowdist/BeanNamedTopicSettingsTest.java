package io.mateu.workflowdist;

import io.mateu.workflowdist.support.DistInfra;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.common.config.ConfigResource;
import org.junit.jupiter.api.*;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * TopicStreamOperations: a topic named like a bean is sent «with the topic's own binding properties». Its Kafka ones
 * (spring.cloud.stream.kafka.bindings.&lt;topic&gt;.producer.*) go with it.
 */
@TestMethodOrder(MethodOrderer.MethodName.class)
class BeanNamedTopicSettingsTest extends OversizedRecordsSupport {

    static ConfigurableApplicationContext pod;

    @BeforeAll
    static void start() {
        DistInfra.ensureStarted();
        pod = DistInfra.startOrchestrator(Map.of(
                "spring.cloud.stream.kafka.bindings.oversized-plain.producer.topic.properties[retention.ms]", "7777777",
                "spring.cloud.stream.kafka.bindings.transactionTemplate.producer.topic.properties[retention.ms]", "7777777"));
    }

    @AfterAll
    static void stop() {
        pod.close();
    }

    private String retentionAfterASend(String topic) throws Exception {
        pod.getBean(StreamOperations.class).send(topic, io.mateu.workflow.dtos.events.integration.TaskLogEmitted.class
                .getConstructors()[0].newInstance("t-1", io.mateu.workflow.dtos.MessageType.Info, "hello"));
        try (var admin = AdminClient.create(Map.of("bootstrap.servers", DistInfra.kafkaBootstrapServers()))) {
            var resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
            var value = admin.describeConfigs(List.of(resource)).all().get().get(resource).get("retention.ms").value();
            System.out.println("[oversized] " + topic + " retention.ms=" + value);
            return value;
        }
    }

    @Test
    void a_control_aTopicThatIsNoBean() throws Exception {
        assertThat(retentionAfterASend("oversized-plain")).isEqualTo("7777777");
    }

    @Test
    void b_aTopicNamedLikeABean() throws Exception {
        assertThat(pod.containsBean("transactionTemplate")).isTrue();
        assertThat(retentionAfterASend("transactionTemplate")).isEqualTo("7777777");
    }
}
