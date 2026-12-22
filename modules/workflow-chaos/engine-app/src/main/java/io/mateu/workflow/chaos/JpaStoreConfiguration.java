package io.mateu.workflow.chaos;

import org.springframework.boot.autoconfigure.AutoConfigurationPackage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;

/** The engine's JPA repositories and entities, on {@code workflow.persistence=jpa} only (as the embedded testbench). */
@Configuration
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@EnableJpaRepositories(basePackages = "io.mateu.workflow")
@AutoConfigurationPackage(basePackages = "io.mateu.workflow")
class JpaStoreConfiguration {
}
