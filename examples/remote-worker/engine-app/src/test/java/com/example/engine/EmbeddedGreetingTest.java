package com.example.engine;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The handlers in the engine's JVM: worker-embedded on the classpath, nothing to configure. */
@SpringBootTest
class EmbeddedGreetingTest {

    @Autowired ProcessUpstreamEventUseCase upstream;
    @Autowired ProcessRepository processes;

    @Test
    void theEmbeddedWorkerGreets() {
        upstream.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("greeting", "embedded-1",
                List.of(new Variable("name", "Ana")))));

        await().atMost(Duration.ofSeconds(10)).until(() ->
                processes.findByBusinessKey("embedded-1").orElseThrow().getStatus() == ProcessStatus.COMPLETED);
        assertThat(processes.findByBusinessKey("embedded-1").orElseThrow().getVariables())
                .anySatisfy(variable -> {
                    assertThat(variable.name()).isEqualTo("greeting");
                    assertThat(variable.value()).isEqualTo("Hello, Ana!");
                });
    }
}
