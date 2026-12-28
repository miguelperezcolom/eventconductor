package io.mateu.formse2e.jpa;

import io.mateu.formse2e.support.AbstractTaskAnswersJourney;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

/** The same journey where the row locks are PostgreSQL's (Testcontainers); skipped without Docker. */
@EnabledIf("dockerIsAvailable")
@SpringBootTest(classes = JpaFormsApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "workflow.mode=embedded",
                "workflow.persistence=jpa",
                "forms.persistence=jpa",
                "workflow.security.trust-forwarded-token=true",
                "forms.directory-import.directories[0]=src/test/resources/forms",
                "workflow.cron-enabled=false",
                "workflow.outbox-poll-interval-ms=50",
                "spring.jpa.open-in-view=true",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "spring.flyway.enabled=false",
                "forms.schema.enabled=false",
        })
class TaskAnswersPostgresE2eTest extends AbstractTaskAnswersJourney {

    static boolean dockerIsAvailable() {
        return DockerClientFactory.instance().isDockerAvailable();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        // Closed by Testcontainers when this JVM ends, after the application that uses it.
        var postgres = new PostgreSQLContainer<>("postgres:16-alpine");
        postgres.start();
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }
}
