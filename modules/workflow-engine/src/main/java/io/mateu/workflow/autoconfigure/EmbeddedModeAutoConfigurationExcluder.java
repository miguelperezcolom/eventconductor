package io.mateu.workflow.autoconfigure;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.util.ClassUtils;

import java.util.*;

/**
 * When workflow.mode=embedded, automatically excludes Kafka/Cloud Stream autoconfiguration classes
 * so the user does not have to list them manually in spring.autoconfigure.exclude.
 * When workflow.persistence=memory or mongo, JPA autoconfiguration is also excluded; and unless
 * workflow.persistence=mongo (or a store's own persistence property is mongo), MongoDB's is, so an optional Mongo driver on the classpath connects nowhere.
 */
public class EmbeddedModeAutoConfigurationExcluder implements EnvironmentPostProcessor, Ordered {

    private static final List<String> KAFKA_CLASSES = List.of(
            "org.springframework.cloud.stream.config.BindingServiceConfiguration",
            "org.springframework.cloud.stream.config.BindersHealthIndicatorAutoConfiguration",
            "org.springframework.cloud.stream.config.ChannelsEndpointAutoConfiguration",
            "org.springframework.cloud.stream.config.BindingsEndpointAutoConfiguration",
            "org.springframework.cloud.stream.function.FunctionConfiguration",
            "org.springframework.cloud.stream.binder.kafka.streams.KafkaStreamsBinderSupportAutoConfiguration",
            "org.springframework.cloud.stream.binder.kafka.streams.function.KafkaStreamsFunctionAutoConfiguration",
            "org.springframework.cloud.stream.binder.kafka.streams.ExtendedBindingHandlerMappingsProviderAutoConfiguration",
            "org.springframework.cloud.stream.binder.kafka.streams.endpoint.KafkaStreamsTopologyEndpointAutoConfiguration",
            "org.springframework.cloud.stream.binder.kafka.config.ExtendedBindingHandlerMappingsProviderConfiguration",
            "org.springframework.cloud.stream.binder.kafka.config.MessageConverterHelperConfiguration"
    );

    private static final List<String> JPA_CLASSES = List.of(
            // Spring Boot 4 relocated (and renamed) these auto-configuration classes into
            // per-technology modules. They are referenced by name, so a stale string would
            // silently stop excluding JPA in workflow.persistence=memory mode.
            "org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration",
            "org.springframework.boot.data.jpa.autoconfigure.DataJpaRepositoriesAutoConfiguration"
    );

    private static final List<String> MONGO_CLASSES = List.of(
            "org.springframework.boot.mongodb.autoconfigure.MongoAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.MongoReactiveAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.health.MongoHealthContributorAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.health.MongoReactiveHealthContributorAutoConfiguration",
            "org.springframework.boot.mongodb.autoconfigure.metrics.MongoMetricsAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoReactiveAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoReactiveRepositoriesAutoConfiguration",
            "org.springframework.boot.data.mongodb.autoconfigure.DataMongoRepositoriesAutoConfiguration"
    );

    /** The stores that can live in MongoDB, each with its own persistence property besides the engine's. */
    static final List<String> MONGO_STORE_PROPERTIES = List.of("forms.persistence", "rules.persistence",
            "workflow.credentials.persistence", "workflow.poll.persistence");

    private static boolean usesMongo(ConfigurableEnvironment environment, String persistence) {
        return "mongo".equals(persistence)
                || MONGO_STORE_PROPERTIES.stream().anyMatch(p -> "mongo".equals(environment.getProperty(p)));
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String persistence = environment.getProperty("workflow.persistence", "memory");

        List<String> toExclude = new ArrayList<>();
        if (!usesMongo(environment, persistence)) {
            MONGO_CLASSES.stream()
                    .filter(c -> ClassUtils.isPresent(c, null))
                    .forEach(toExclude::add);
        }

        boolean embedded = "embedded".equals(environment.getProperty("workflow.mode", "embedded"));
        if (embedded) {
            KAFKA_CLASSES.stream()
                    .filter(c -> ClassUtils.isPresent(c, null))
                    .forEach(toExclude::add);
        }

        if (embedded && ("memory".equals(persistence) || "mongo".equals(persistence))) {
            JPA_CLASSES.stream()
                    .filter(c -> ClassUtils.isPresent(c, null))
                    .forEach(toExclude::add);
        }

        if (toExclude.isEmpty()) return;

        String[] existing = environment.getProperty("spring.autoconfigure.exclude", String[].class, new String[0]);
        Set<String> merged = new LinkedHashSet<>(Arrays.asList(existing));
        merged.addAll(toExclude);

        Map<String, Object> props = new HashMap<>();
        props.put("spring.autoconfigure.exclude", String.join(",", merged));
        environment.getPropertySources().addFirst(
                new MapPropertySource("workflow-engine-embedded-excludes", props)
        );
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
