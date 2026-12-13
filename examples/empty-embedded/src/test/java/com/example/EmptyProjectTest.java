package com.example;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The Quick Start's application, started the way {@code mvn spring-boot:run} starts it: a servlet web
 * server on a real port, memory persistence, only {@code workflow-engine} on the classpath.
 *
 * <p>Up to 2.48.1 this did not start: {@code jakarta/servlet/Filter.class} missing (spring-boot-starter-webmvc
 * was optional), no {@code EmbeddedTaskExecutor} bean for a workflow without tasks, and
 * {@code TypeNotPresentException: JdbcTemplate} from the batch-operations job in memory mode.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class EmptyProjectTest {

    @Autowired
    ProcessRepository processes;

    @Autowired
    ProcessUpstreamEventUseCase upstream;

    @LocalServerPort
    int port;

    @Test
    void theQuickStartProcessRunsItsActionStepThroughTheWorkerAndCompletes() {
        // Started by HelloWorldStarter as the application came up; served by WorkerConfig's executor.
        var process = completed("my-first-process");
        assertThat(variable(process, "greeting")).isEqualTo("Hello, Alice!");
    }

    @Test
    void aStartTransformEndWorkflowCompletes() {
        upstream.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("hello-transform",
                "transform-1", List.of(new io.mateu.workflow.dtos.Variable("name", "Ana")))));

        assertThat(variable(completed("transform-1"), "greeting")).isEqualTo("Hello, Ana.");
    }

    @Test
    void theEngineServesHttp() throws Exception {
        // No API key and no Spring Security: the engine's REST API refuses, but it is there to refuse.
        var response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/workflow/api/processes")).build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(401);
    }

    @Test
    void withoutAWebServerItRunsAndStopsCleanly() {
        // As the local runner and the test kit start it: the servlet classes are there, no server is.
        ConfigurableApplicationContext context = new SpringApplicationBuilder(MyApplication.class)
                .web(WebApplicationType.NONE)
                .run();
        try {
            var repository = context.getBean(ProcessRepository.class);
            await().atMost(Duration.ofSeconds(10)).until(() -> repository.findByBusinessKey("my-first-process")
                    .map(Process::getStatus).orElse(null) == ProcessStatus.COMPLETED);
        } finally {
            context.close();
        }
        assertThat(context.isActive()).isFalse();
    }

    private Process completed(String businessKey) {
        await().atMost(Duration.ofSeconds(10)).until(() -> processes.findByBusinessKey(businessKey)
                .map(Process::getStatus).orElse(null) == ProcessStatus.COMPLETED);
        return processes.findByBusinessKey(businessKey).orElseThrow();
    }

    private static String variable(Process process, String name) {
        return process.getVariables().stream().filter(v -> name.equals(v.name()))
                .map(Variable::value).findFirst().orElse(null);
    }
}
