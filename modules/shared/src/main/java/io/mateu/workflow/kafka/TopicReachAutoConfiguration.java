package io.mateu.workflow.kafka;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.cloud.stream.binder.kafka.properties.KafkaBinderConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

import java.time.Duration;
import java.util.Map;

/** {@link TopicReach} for the applications that send to Kafka, asking with the settings of the binder's producers. */
@AutoConfiguration
@ConditionalOnClass(name = {"org.springframework.cloud.stream.binder.kafka.properties.KafkaBinderConfigurationProperties",
        "org.apache.kafka.clients.producer.KafkaProducer"})
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
public class TopicReachAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    TopicReach eventconductorTopicReach(Environment environment, ObjectProvider<KafkaConnectionDetails> connection) {
        var grace = environment.getProperty("workflow.kafka.unreachable-topic-grace", Duration.class, Duration.ofSeconds(5));
        return new TopicReach(probe(environment, connection), binding -> topicOf(environment, binding), grace);
    }

    private static TopicReach.Probe probe(Environment environment, ObjectProvider<KafkaConnectionDetails> connection) {
        var bound = Binder.get(environment);
        if (bound.bind("spring.cloud.stream.binders", Bindable.mapOf(String.class, Object.class)).isBound()) {
            return null; // several clusters, each with settings of its own: which one a topic is in is the binder's to know
        }
        var kafka = bound.bindOrCreate("spring.kafka", KafkaProperties.class);
        var binder = new KafkaBinderConfigurationProperties(kafka, connection);
        bound.bind("spring.cloud.stream.kafka.binder", Bindable.ofInstance(binder));
        return binder.isAutoCreateTopics() ? null : new ProducerTopicProbe(Map.copyOf(withoutNulls(binder.mergedProducerConfiguration())));
    }

    private static Map<String, Object> withoutNulls(Map<String, Object> settings) {
        var result = new java.util.HashMap<>(settings);
        result.values().removeIf(java.util.Objects::isNull);
        return result;
    }

    private static String topicOf(Environment environment, String binding) {
        var destination = environment.getProperty("spring.cloud.stream.bindings.[" + binding + "].destination",
                environment.getProperty("spring.cloud.stream.bindings." + binding + ".destination"));
        return destination == null || destination.isBlank() ? binding : destination;
    }
}
