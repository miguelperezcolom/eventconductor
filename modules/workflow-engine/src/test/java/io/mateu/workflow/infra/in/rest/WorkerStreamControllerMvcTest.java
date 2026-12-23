package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskSignal;
import io.mateu.workflow.application.httpworkers.HttpTaskStreams;
import io.mateu.workflow.application.httpworkers.HttpTaskWaiters;
import io.mateu.workflow.application.httpworkers.HttpWorkerMetrics;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.HttpWorkersSseProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.out.memory.InMemoryHttpTaskQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** The stream endpoint's refusals, before any stream starts; streaming itself is WorkerStreamE2eTest's. */
class WorkerStreamControllerMvcTest {

    InMemoryHttpTaskQueue queue = new InMemoryHttpTaskQueue();
    HttpTaskSignal signal = new HttpTaskSignal();
    HttpTaskService service = new HttpTaskService(queue, event -> { }, HttpWorkerMetrics.none(), Clock.systemUTC());
    HttpWorkersProperties properties = new HttpWorkersProperties();
    MessageApiProperties apiProperties = new MessageApiProperties();
    HttpTaskWaiters waiters;
    HttpTaskStreams streams;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        properties.setApiKeys(new java.util.LinkedHashMap<>(Map.of("python", "worker-secret")));
        apiProperties.setApiKey("engine-secret");
        waiters = new HttpTaskWaiters(service, signal, HttpWorkerMetrics.none(),
                new HttpTaskWaiters.Settings(10, Duration.ofMillis(100)));
        waiters.start();
        streams = new HttpTaskStreams(service, waiters, queue, signal, new HttpTaskStreams.Settings(
                Duration.ofSeconds(15), 1, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofMillis(100)));
        mvc = MockMvcBuilders.standaloneSetup(new WorkerStreamController(streams, properties,
                new HttpWorkersSseProperties(), apiProperties)).build();
    }

    @AfterEach
    void tearDown() {
        streams.stop();
        waiters.stop();
    }

    private int status(String query, String key) throws Exception {
        var request = get("/workflow/api/workers/stream" + query).accept("text/event-stream");
        if (key != null) {
            request = request.header("X-Api-Key", key);
        }
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }

    @Test
    void headOpensNoStream() throws Exception {
        // Spring would serve HEAD with the GET handler: it would lease tasks into a response nobody reads
        var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .head("/workflow/api/workers/stream?workerId=w&topics=payments").header("X-Api-Key", "worker-secret"))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(405);
        assertThat(response.getHeader("Allow")).isEqualTo("GET");
        assertThat(streams.openCount()).isZero();
    }

    @Test
    void noCredentialNoStream() throws Exception {
        assertThat(status("?workerId=w&topics=payments", null)).isEqualTo(401);
        assertThat(status("?workerId=w&topics=payments", "wrong")).isEqualTo(401);
        assertThat(streams.openCount()).isZero();
    }

    @Test
    void aStreamNeedsAWorkerAndTopics() throws Exception {
        assertThat(status("?topics=payments", "worker-secret")).isEqualTo(400);
        assertThat(status("?workerId=w&topics=,", "worker-secret")).isEqualTo(400);
        assertThat(status("?workerId=" + "x".repeat(300) + "&topics=payments", "worker-secret")).isEqualTo(400);
    }

    @Test
    void theEngineKeyOpensAStreamAndPastMaxStreamsANewOneGets429() throws Exception {
        var first = mvc.perform(get("/workflow/api/workers/stream?workerId=w&topics=payments,refunds&maxTasks=500")
                .header("X-Api-Key", "engine-secret")).andReturn();
        assertThat(first.getRequest().isAsyncStarted()).isTrue();
        assertThat(first.getResponse().getContentAsString()).contains("event:open").contains("\"maxTasks\":100");
        assertThat(streams.openCount()).isEqualTo(1);

        var refused = mvc.perform(get("/workflow/api/workers/stream?workerId=w2&topics=payments")
                .header("X-Api-Key", "worker-secret")).andReturn().getResponse();
        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
        assertThat(refused.getContentAsString()).contains("OVERLOADED");
        assertThat(Set.of(streams.openCount())).containsExactly(1);
    }
}
