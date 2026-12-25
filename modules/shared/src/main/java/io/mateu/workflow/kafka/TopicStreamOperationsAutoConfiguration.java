package io.mateu.workflow.kafka;

import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/** Whoever sends through {@code StreamOperations} gets {@link TopicStreamOperations}; the bridge itself stays as it is. */
@AutoConfiguration(afterName = "org.springframework.cloud.stream.function.FunctionConfiguration")
@ConditionalOnClass(name = "org.springframework.cloud.stream.function.StreamBridge")
public class TopicStreamOperationsAutoConfiguration {

    @Bean("eventconductorTopicStreamOperations")
    @Primary
    @ConditionalOnBean(StreamBridge.class)
    TopicStreamOperations topicStreamOperations(StreamBridge streamBridge, ConfigurableListableBeanFactory beans) {
        return new TopicStreamOperations(streamBridge, beans);
    }
}
