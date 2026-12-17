package io.mateu.workflow.autoconfigure;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/** MongoDB's auto-configuration stays in when the engine, or any store with a property of its own, is on mongo. */
class MongoAutoConfigurationExclusionTest {

    private static String excluded(String... properties) {
        var environment = new MockEnvironment();
        for (int i = 0; i < properties.length; i += 2) {
            environment.setProperty(properties[i], properties[i + 1]);
        }
        new EmbeddedModeAutoConfigurationExcluder().postProcessEnvironment(environment, new SpringApplication());
        return environment.getProperty("spring.autoconfigure.exclude", "");
    }

    @Test
    void mongoIsLeftOutUnlessSomethingIsKeptThere() {
        assertThat(excluded("workflow.persistence", "jpa")).contains("DataMongoAutoConfiguration");
        assertThat(excluded("workflow.persistence", "mongo")).doesNotContain("Mongo");
        assertThat(excluded("workflow.persistence", "jpa", "forms.persistence", "mongo")).doesNotContain("Mongo");
        assertThat(excluded("workflow.credentials.persistence", "mongo")).doesNotContain("Mongo");
    }
}
