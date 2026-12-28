package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.infra.in.startup.StartupDefinitionImport;
import io.mateu.workflow.trigger.camel.CamelTriggersAutoConfiguration;
import io.mateu.workflow.trigger.files.FileDropAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The first start of an application whose definitions are not in the database yet, with files already waiting for its
 * triggers: they are looked at once the definitions are there, not consumed for nobody.
 */
@ImportAutoConfiguration({CamelTriggersAutoConfiguration.class, FileDropAutoConfiguration.class})
@Import(FirstStartWithFilesWaitingJpaE2eTest.SlowImport.class)
class FirstStartWithFilesWaitingJpaE2eTest extends AbstractJpaE2eTest {

    @TempDir static Path camel;
    @TempDir static Path drop;

    @DynamicPropertySource
    static void triggers(DynamicPropertyRegistry registry) throws IOException {
        Files.writeString(camel.resolve("waiting.json"), "{\"orderId\": \"camel-waiting\"}");
        Files.writeString(drop.resolve("drop-waiting"), "x");
        registry.add("workflow.camel.triggers.first-start.from", () -> "file:" + camel + "?initialDelay=0&delay=100");
        registry.add("workflow.camel.triggers.first-start.destination", () -> "first-start-camel");
        registry.add("workflow.files.drops.first-start.path", drop::toString);
        registry.add("workflow.files.drops.first-start.destination", () -> "first-start-drop");
        registry.add("workflow.files.drops.first-start.claim", () -> "move");
        registry.add("workflow.files.drops.first-start.settle", () -> "PT0S");
        registry.add("workflow.files.drops.first-start.every", () -> "PT1S");
    }

    /** Definitions that take a while to import, as they do from many files or a slow database. */
    @TestConfiguration
    static class SlowImport {
        @Bean
        @Order(-200)
        StartupDefinitionImport slowImport() {
            return () -> {
                try {
                    Thread.sleep(4_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
        }
    }

    @Test
    void theFilesThatWereWaitingStartTheirProcesses() {
        awaitStatus("camel-waiting", ProcessStatus.COMPLETED);
        awaitStatus("drop-waiting", ProcessStatus.COMPLETED);
    }
}
