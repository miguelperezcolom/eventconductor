package io.mateu.workflow.infra.in.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.httpworkers.HttpTaskInbox;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskSignal;
import io.mateu.workflow.application.httpworkers.HttpTaskWaiters;
import io.mateu.workflow.application.httpworkers.HttpWorkerMetrics;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.StepsInjected;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.out.memory.InMemoryHttpTaskQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Every worker endpoint through the dispatcher, over the real service and an in-memory queue. */
class WorkerApiControllerMvcTest {

    static final String WORKER_KEY = "worker-secret";
    static final String ENGINE_KEY = "engine-secret";
    static final ObjectMapper JSON = new ObjectMapper();

    InMemoryHttpTaskQueue queue = new InMemoryHttpTaskQueue();
    /** The worker's replies, as the engine gets them. */
    List<DomainEvent> published = new ArrayList<>();
    /** What activations reported (2.49): RUNNING for the holder, a redelivery's log line before it. */
    List<DomainEvent> reports = java.util.Collections.synchronizedList(new ArrayList<>());
    boolean engineDown;
    HttpTaskSignal signal = new HttpTaskSignal();
    HttpTaskInbox inbox = new HttpTaskInbox(queue, signal, HttpWorkerMetrics.none(), Clock.systemUTC());
    HttpTaskService service = new HttpTaskService(queue, event -> {
        if (engineDown) {
            throw new IllegalStateException("down");
        }
        (isActivationReport(event) ? reports : published).add(event);
    }, HttpWorkerMetrics.none(), Clock.systemUTC());

    static boolean isActivationReport(DomainEvent event) {
        return event instanceof TaskStatusChanged changed && changed.status() == TaskStatus.RUNNING
                || event instanceof TaskLogEmitted line && line.message().startsWith("Task redelivered to worker");
    }
    HttpWorkersProperties properties = new HttpWorkersProperties();
    MessageApiProperties apiProperties = new MessageApiProperties();
    HttpTaskWaiters waiters;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        properties.setApiKeys(new java.util.LinkedHashMap<>(Map.of("python", WORKER_KEY, "blank", " ")));
        properties.setMaxWaiting(2);
        properties.setMaxWait(Duration.ofSeconds(2));
        apiProperties.setApiKey(ENGINE_KEY);
        waiters = new HttpTaskWaiters(service, signal, HttpWorkerMetrics.none(),
                new HttpTaskWaiters.Settings(properties.getMaxWaiting(), Duration.ofMillis(100)));
        waiters.start();
        mvc = MockMvcBuilders.standaloneSetup(new WorkerApiController(service, waiters, properties, apiProperties))
                .build();
    }

    @AfterEach
    void tearDown() {
        waiters.stop();
    }

    private void dispatch(String id, int attempt) {
        inbox.dispatched(new TaskExecutionRequested(id, "p-" + id, "wd", "charge", "charge@1",
                List.of(new Variable("amount", "42")), attempt), "payments");
    }

    /** A reply that names no lease is sent with the task's current one, as its holder does. */
    private MvcResult call(String path, String key, String body) throws Exception {
        if (path.startsWith("/tasks/") && body.startsWith("{\"attempt\"") && !body.contains("leaseToken")) {
            var token = queue.find(path.split("/")[2]).map(io.mateu.workflow.application.httpworkers.HttpTask::leaseToken).orElse("none");
            body = "{\"leaseToken\": \"" + token + "\", " + body.substring(1);
        }
        return send(path, key, body);
    }

    @Test
    void aReplyHasToPresentTheLeaseItsTaskWasHandedOverWith() throws Exception {
        dispatch("se-1", 1);
        activate(WORKER_KEY, "py-1", 0);

        for (var endpoint : new String[]{"complete", "fail", "inject", "log", "resources", "variables"}) {
            var rest = "\"attempt\": 1, \"steps\": [], \"message\": \"m\", \"name\": \"n\", \"url\": \"https://e.com\","
                    + " \"variables\": {\"a\": 1}}";
            var without = send("/tasks/se-1/" + endpoint, WORKER_KEY, "{" + rest);
            assertThat(without.getResponse().getStatus()).as(endpoint).isEqualTo(400);
            assertThat(without.getResponse().getContentAsString()).contains("leaseToken is required");
            var foreign = send("/tasks/se-1/" + endpoint, WORKER_KEY, "{\"leaseToken\": \"guessed\", " + rest);
            assertThat(foreign.getResponse().getStatus()).as(endpoint).isEqualTo(409);
            assertThat(json(foreign).path("reason").asText()).isEqualTo("LEASE_LOST");
        }
        assertThat(published).isEmpty();
    }

    private MvcResult send(String path, String key, String body) throws Exception {
        var request = post("/workflow/api/workers" + path).contentType("application/json").content(body);
        if (key != null) {
            request = request.header("X-Api-Key", key);
        }
        var first = mvc.perform(request).andReturn();
        if (first.getRequest().isAsyncStarted()) {
            first.getAsyncResult(10_000);
            return mvc.perform(asyncDispatch(first)).andReturn();
        }
        return first;
    }

    private static JsonNode json(MvcResult result) throws Exception {
        return JSON.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode activate(String key, String workerId, long waitMs) throws Exception {
        var result = call("/activate", key, "{\"workerId\": \"" + workerId + "\", \"topics\": [\"payments\", \" \"],"
                + " \"maxTasks\": 10, \"leaseMs\": 30000, \"waitMs\": " + waitMs + "}");
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return json(result);
    }

    @Test
    void activateHandsOutTasksWithEverythingAWorkerNeeds() throws Exception {
        dispatch("se-1", 2);

        var body = activate(WORKER_KEY, "py-1", 1_000);

        var task = body.path("tasks").get(0);
        assertThat(task.path("id").asText()).isEqualTo("se-1");
        assertThat(task.path("processId").asText()).isEqualTo("p-se-1");
        assertThat(task.path("workflowDefinitionId").asText()).isEqualTo("wd");
        assertThat(task.path("stepId").asText()).isEqualTo("charge");
        assertThat(task.path("taskId").asText()).isEqualTo("charge@1");
        assertThat(task.path("topic").asText()).isEqualTo("payments");
        assertThat(task.path("variables").path("amount").asText()).isEqualTo("42");
        assertThat(task.path("attempt").asInt()).isEqualTo(2);
        assertThat(task.path("delivery").asInt()).isEqualTo(1);
        assertThat(task.path("leaseToken").asText()).isNotBlank();
        var deadline = Instant.parse(task.path("deadline").asText());
        assertThat(deadline).isBetween(Instant.now().plusSeconds(20), Instant.now().plusSeconds(31));
        assertThat(task.has("initiator")).as("no initiator known: none sent").isFalse();
    }

    @Test
    void aLeasedTaskIsHandedOverWithWhoItsProcessRunsFor() throws Exception {
        var ana = new io.mateu.workflow.security.Initiator("user", "ana", List.of("agent"), List.of(),
                java.util.Map.of("tenant", "acme"));
        service.initiators(processId -> "p-se-9".equals(processId) ? ana : null);
        dispatch("se-9", 1);

        var task = activate(WORKER_KEY, "py-1", 1_000).path("tasks").get(0);

        assertThat(task.path("initiator").path("type").asText()).isEqualTo("user");
        assertThat(task.path("initiator").path("subject").asText()).isEqualTo("ana");
        assertThat(task.path("initiator").path("roles").get(0).asText()).isEqualTo("agent");
        assertThat(task.path("initiator").path("claims").path("tenant").asText()).isEqualTo("acme");
    }

    @Test
    void aLeasedTaskIsSignedAtTheLeaseAndTheWorkerCanVerifyWhatItReceived() throws Exception {
        var keys = io.mateu.workflow.security.signing.SigningKeys.generated();
        var assertions = new io.mateu.workflow.infra.security.TaskAssertions(true, keys, "eventconductor", Duration.ofMinutes(5));
        service.assertions(task -> task.signedAs(assertions.sign(task.toRequested(), task.topic())));
        dispatch("se-10", 1);

        var task = activate(WORKER_KEY, "py-1", 1_000).path("tasks").get(0);

        var variables = new java.util.ArrayList<io.mateu.workflow.dtos.Variable>();
        task.path("variables").properties().forEach(f -> variables.add(new io.mateu.workflow.dtos.Variable(f.getKey(), f.getValue().asText())));
        var received = new io.mateu.workflow.dtos.events.integration.TaskExecutionRequested(task.path("id").asText(),
                task.path("processId").asText(), task.path("workflowDefinitionId").asText(null), task.path("stepId").asText(null),
                task.path("taskId").asText(null), variables, task.hasNonNull("attempt") ? task.get("attempt").asInt() : null)
                .withAssertion(task.path("assertion").asText());
        var verifier = new io.mateu.workflow.security.signing.TaskAssertionVerifier(
                io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode.ENFORCE, keys::publicJwks, "eventconductor",
                List.of(task.path("topic").asText()), null, null);
        assertThat(verifier.verify(received).valid()).isTrue();
    }

    @Test
    void aStoppingWorkerEndsItsLongPollSoTheNextTaskGoesToALiveOne() throws Exception {
        // w1's long-poll is held by the engine; the worker then stops without reading it.
        var held = mvc.perform(post("/workflow/api/workers/activate").contentType("application/json")
                .header("X-Api-Key", WORKER_KEY).content("{\"workerId\": \"w1\", \"topics\": [\"payments\"],"
                        + " \"leaseMs\": 30000, \"waitMs\": 20000}")).andReturn();
        assertThat(held.getRequest().isAsyncStarted()).isTrue();
        await().atMost(Duration.ofSeconds(2)).until(() -> waiters.waitingCount() == 1);

        var deactivated = call("/deactivate", WORKER_KEY, "{\"workerId\": \"w1\"}");
        assertThat(deactivated.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(deactivated).path("ended").asInt()).isEqualTo(1);
        var answer = (WorkerApiController.Activation) held.getAsyncResult(2_000);
        assertThat(answer.tasks()).isEmpty();
        assertThat(waiters.waitingCount()).isZero();

        // A task queued now is not leased to w1's dead request: the next worker gets it at once.
        dispatch("se-after-stop", 1);
        var tasks = activate(WORKER_KEY, "w2", 1_000).path("tasks");
        assertThat(tasks).hasSize(1);
        assertThat(tasks.get(0).path("id").asText()).isEqualTo("se-after-stop");
        assertThat(tasks.get(0).path("delivery").asInt()).isEqualTo(1);

        assertThat(json(call("/deactivate", WORKER_KEY, "{\"workerId\": \"nobody\"}")).path("ended").asInt()).isZero();
        assertThat(call("/deactivate", WORKER_KEY, "{}").getResponse().getStatus()).isEqualTo(400);
        assertThat(call("/deactivate", null, "{\"workerId\": \"w1\"}").getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void aTaskGivenBackGoesToTheNextWorkerAtOnceAndOnlyWithItsLeaseToken() throws Exception {
        dispatch("se-back", 1);
        var task = activate(WORKER_KEY, "w1", 1_000).path("tasks").get(0);

        assertThat(call("/tasks/se-back/release", WORKER_KEY, "{\"leaseToken\": \"not-the-token\"}")
                .getResponse().getStatus()).isEqualTo(204);
        assertThat(activate(WORKER_KEY, "w2", 0).path("tasks")).as("still w1's").isEmpty();

        assertThat(call("/tasks/se-back/release", WORKER_KEY,
                "{\"leaseToken\": \"" + task.path("leaseToken").asText() + "\"}").getResponse().getStatus()).isEqualTo(204);
        var again = activate(WORKER_KEY, "w2", 1_000).path("tasks");
        assertThat(again).hasSize(1);
        assertThat(again.get(0).path("id").asText()).isEqualTo("se-back");
        assertThat(again.get(0).path("delivery").asInt()).isEqualTo(2);

        assertThat(call("/tasks/se-back/release", WORKER_KEY, "{}").getResponse().getStatus()).isEqualTo(400);
        assertThat(call("/tasks/gone/release", WORKER_KEY, "{\"leaseToken\": \"x\"}").getResponse().getStatus())
                .isEqualTo(204);
    }

    @Test
    void anActivationThatFindsNothingAnswersAnEmptyList() throws Exception {
        assertThat(activate(WORKER_KEY, "py-1", 200).path("tasks")).isEmpty();
        assertThat(activate(WORKER_KEY, "py-1", 0).path("tasks")).isEmpty();
    }

    @Test
    void aMalformedActivationIsRefused() throws Exception {
        assertThat(call("/activate", WORKER_KEY, "{\"topics\": [\"payments\"]}").getResponse().getStatus())
                .isEqualTo(400);
        assertThat(call("/activate", WORKER_KEY, "{\"workerId\": \"w\", \"topics\": [\" \"]}").getResponse().getStatus())
                .isEqualTo(400);
        assertThat(call("/activate", WORKER_KEY, "{\"workerId\": \"w\"}").getResponse().getStatus()).isEqualTo(400);
        var tooLong = "x".repeat(300);
        assertThat(call("/activate", WORKER_KEY, "{\"workerId\": \"" + tooLong + "\", \"topics\": [\"payments\"]}")
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(mvc.perform(post("/workflow/api/workers/activate").header("X-Api-Key", WORKER_KEY))
                .andReturn().getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    void pastMaxWaitingAnActivationGets429WithRetryAfter() throws Exception {
        waiters.activate("a", java.util.Set.of("payments"), 1, Duration.ofSeconds(5), Duration.ofSeconds(5));
        waiters.activate("b", java.util.Set.of("payments"), 1, Duration.ofSeconds(5), Duration.ofSeconds(5));

        var result = call("/activate", WORKER_KEY, "{\"workerId\": \"c\", \"topics\": [\"payments\"], \"waitMs\": 100}");

        assertThat(result.getResponse().getStatus()).isEqualTo(429);
        assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("1");
        assertThat(json(result).path("reason").asText()).isEqualTo("OVERLOADED");
    }

    @Test
    void completeAnswers204AndTheEngineGetsTheVariables() throws Exception {
        dispatch("se-1", 1);
        activate(WORKER_KEY, "py-1", 0);

        var result = call("/tasks/se-1/complete", WORKER_KEY,
                "{\"attempt\": 1, \"variables\": {\"chargeId\": \"ch-1\", \"total\": 10, \"ok\": true}}");

        assertThat(result.getResponse().getStatus()).isEqualTo(204);
        var reply = (TaskStatusChanged) published.get(0);
        assertThat(reply.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(reply.variables()).containsExactly(new Variable("chargeId", "ch-1"), new Variable("total", "10"),
                new Variable("ok", "true"));
    }

    @Test
    void aReplyForAGoneTaskIs404AndForAReplacedDispatch409() throws Exception {
        assertThat(call("/tasks/nope/complete", WORKER_KEY, "{\"attempt\": 1}").getResponse().getStatus())
                .isEqualTo(404);

        dispatch("se-1", 1);
        activate(WORKER_KEY, "py-1", 0);
        dispatch("se-1", 2);
        var stale = call("/tasks/se-1/complete", WORKER_KEY, "{\"attempt\": 1, \"variables\": {}}");
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(stale).path("reason").asText()).isEqualTo("STALE_ATTEMPT");
        assertThat(published).isEmpty();

        assertThat(call("/tasks/se-1/complete", WORKER_KEY, "{}").getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    void failCarriesTheCodeMessageAndRetryability() throws Exception {
        dispatch("se-1", 1);
        activate(WORKER_KEY, "py-1", 0);

        var result = call("/tasks/se-1/fail", WORKER_KEY,
                "{\"attempt\": 1, \"code\": \"CARD_DECLINED\", \"message\": \"no funds\", \"retryable\": false}");

        assertThat(result.getResponse().getStatus()).isEqualTo(204);
        assertThat(((TaskLogEmitted) published.get(0)).message()).isEqualTo("[non-retryable] CARD_DECLINED: no funds");
        assertThat(((TaskStatusChanged) published.get(1)).nonRetryable()).isTrue();

        dispatch("se-2", 1);
        activate(WORKER_KEY, "py-1", 0);
        assertThat(call("/tasks/se-2/fail", WORKER_KEY, "{\"attempt\": 1}").getResponse().getStatus()).isEqualTo(204);
        assertThat(((TaskStatusChanged) published.get(3)).nonRetryable()).isFalse();
    }

    @Test
    void aHeartbeatExtendsTheLeaseAndCarriesTheCancellation() throws Exception {
        dispatch("se-1", 1);
        var token = activate(WORKER_KEY, "py-1", 0).path("tasks").get(0).path("leaseToken").asText();

        var beat = call("/tasks/se-1/heartbeat", WORKER_KEY, "{\"leaseToken\": \"" + token + "\", \"extendMs\": 60000}");
        assertThat(beat.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(beat).path("cancelled").asBoolean()).isFalse();
        assertThat(Instant.parse(json(beat).path("deadline").asText())).isAfter(Instant.now().plusSeconds(50));

        var lost = call("/tasks/se-1/heartbeat", WORKER_KEY, "{\"leaseToken\": \"other\"}");
        assertThat(lost.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(lost).path("reason").asText()).isEqualTo("LEASE_LOST");

        inbox.cancelled("se-1");
        var cancelled = call("/tasks/se-1/heartbeat", WORKER_KEY, "{\"leaseToken\": \"" + token + "\"}");
        assertThat(cancelled.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(cancelled).path("cancelled").asBoolean()).isTrue();

        assertThat(call("/tasks/se-1/heartbeat", WORKER_KEY, "{\"leaseToken\": \"" + token + "\"}")
                .getResponse().getStatus()).isEqualTo(404);
        assertThat(call("/tasks/se-1/heartbeat", WORKER_KEY, "{}").getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    void injectSendsTheStepsToTheEngine() throws Exception {
        dispatch("se-1", 1);
        activate(WORKER_KEY, "py-1", 0);

        var result = call("/tasks/se-1/inject", WORKER_KEY,
                "{\"attempt\": 1, \"steps\": [{\"id\": \"extra\", \"type\": \"ACTION\"}]}");
        assertThat(result.getResponse().getStatus()).isEqualTo(204);
        assertThat(((StepsInjected) published.get(0)).stepsJson()).contains("\"id\":\"extra\"");

        assertThat(call("/tasks/se-1/inject", WORKER_KEY, "{\"attempt\": 1, \"steps\": \"[]\"}").getResponse().getStatus())
                .isEqualTo(204);
        assertThat(call("/tasks/se-1/inject", WORKER_KEY, "{\"attempt\": 1}").getResponse().getStatus()).isEqualTo(400);
    }

    @Test
    void aReplyTheEngineCannotTakeIs503WithRetryAfter() throws Exception {
        dispatch("se-1", 1);
        activate(WORKER_KEY, "py-1", 0);
        engineDown = true;

        var result = call("/tasks/se-1/complete", WORKER_KEY, "{\"attempt\": 1}");

        assertThat(result.getResponse().getStatus()).isEqualTo(503);
        assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("1");
    }

    @Test
    void theEngineKeyIsAcceptedTooAndAnythingElseIsRefused() throws Exception {
        assertThat(activate(ENGINE_KEY, "w", 0).path("tasks")).isEmpty();
        assertThat(call("/activate", "wrong", "{\"workerId\": \"w\", \"topics\": [\"payments\"]}")
                .getResponse().getStatus()).isEqualTo(401);
        assertThat(call("/activate", null, "{\"workerId\": \"w\", \"topics\": [\"payments\"]}")
                .getResponse().getStatus()).isEqualTo(401);
        assertThat(call("/activate", " ", "{\"workerId\": \"w\", \"topics\": [\"payments\"]}")
                .getResponse().getStatus()).isEqualTo(401);
        for (var path : List.of("/tasks/x/complete", "/tasks/x/fail", "/tasks/x/heartbeat", "/tasks/x/inject",
                "/tasks/x/log", "/tasks/x/resources", "/tasks/x/variables")) {
            assertThat(call(path, "wrong", "{}").getResponse().getStatus()).as(path).isEqualTo(401);
        }
    }

    @Test
    void withNoKeysAtAllAnonymousIsRefusedUnlessAllowed() throws Exception {
        apiProperties.setApiKey(null);
        properties.setApiKeys(Map.of());
        assertThat(call("/activate", null, "{\"workerId\": \"w\", \"topics\": [\"payments\"]}")
                .getResponse().getStatus()).isEqualTo(401);

        apiProperties.setAllowAnonymous(true);
        assertThat(activate(null, "w", 0).path("tasks")).isEmpty();
    }

    // --- 2.49: what an activation tells the engine ---

    private JsonNode activateWithLease(String workerId, long leaseMs) throws Exception {
        var result = call("/activate", WORKER_KEY, "{\"workerId\": \"" + workerId + "\", \"topics\": [\"payments\"],"
                + " \"maxTasks\": 1, \"leaseMs\": " + leaseMs + ", \"waitMs\": 2000}");
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return json(result).path("tasks").get(0);
    }

    @Test
    void activateReportsRunningLeaseExpiryRedeliversToANewHolderAndOnlyTheFirstReplyCounts() throws Exception {
        dispatch("se-1", 1);

        // Activate: the engine hears RUNNING on py-1, for this dispatch.
        var first = activateWithLease("py-1", 1_000);
        assertThat(first.path("delivery").asInt()).isEqualTo(1);
        assertThat(reports).singleElement().isInstanceOfSatisfying(TaskStatusChanged.class, running -> {
            assertThat(running.status()).isEqualTo(TaskStatus.RUNNING);
            assertThat(running.workerId()).isEqualTo("py-1");
            assertThat(running.attempt()).isEqualTo(1);
            assertThat(running.processId()).isEqualTo("p-se-1");
        });

        // The lease (the 1 s minimum) runs out without a heartbeat: the task goes back to the queue,
        // and nothing is reported until somebody takes it.
        Thread.sleep(1_100);
        assertThat(reports).hasSize(1);
        var second = activateWithLease("py-2", 30_000);
        assertThat(second.path("id").asText()).isEqualTo("se-1");
        assertThat(second.path("delivery").asInt()).isEqualTo(2);
        assertThat(reports).hasSize(3);
        assertThat(((TaskLogEmitted) reports.get(1)).message()).startsWith("Task redelivered to worker py-2 (delivery 2)");
        assertThat(((TaskStatusChanged) reports.get(2)).workerId()).isEqualTo("py-2");

        // The first worker lost its lease: its heartbeat says so.
        var lost = call("/tasks/se-1/heartbeat", WORKER_KEY,
                "{\"leaseToken\": \"" + first.path("leaseToken").asText() + "\"}");
        assertThat(lost.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(lost).path("reason").asText()).isEqualTo("LEASE_LOST");

        // The new holder completes: the engine gets COMPLETED, after the RUNNING reports.
        assertThat(call("/tasks/se-1/complete", WORKER_KEY, "{\"attempt\": 1, \"variables\": {\"by\": \"py-2\"}}")
                .getResponse().getStatus()).isEqualTo(204);
        assertThat(published).singleElement().isInstanceOfSatisfying(TaskStatusChanged.class,
                reply -> assertThat(reply.status()).isEqualTo(TaskStatus.COMPLETED));

        // The first worker's late reply finds the task answered, as before.
        assertThat(call("/tasks/se-1/complete", WORKER_KEY, "{\"attempt\": 1, \"variables\": {\"by\": \"py-1\"}}")
                .getResponse().getStatus()).isEqualTo(404);
        assertThat(published).hasSize(1);
        assertThat(reports).as("replies report nothing more").hasSize(3);
    }

    @Test
    void afterARedeliveryAReplyForAReplacedDispatchIsStill409() throws Exception {
        dispatch("se-1", 1);
        activateWithLease("py-1", 1_000);
        Thread.sleep(1_100);
        activateWithLease("py-2", 30_000);
        dispatch("se-1", 2); // the step timed out and was dispatched again

        var stale = call("/tasks/se-1/complete", WORKER_KEY, "{\"attempt\": 1}");
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(stale).path("reason").asText()).isEqualTo("STALE_ATTEMPT");
        assertThat(published).isEmpty();

        var third = activateWithLease("py-3", 30_000);
        assertThat(third.path("attempt").asInt()).isEqualTo(2);
        assertThat(((TaskStatusChanged) reports.getLast()).attempt()).isEqualTo(2);
        assertThat(((TaskStatusChanged) reports.getLast()).workerId()).isEqualTo("py-3");
    }

    // -- reports while the task runs (2.50) ---------------------------------------------------------------

    @Test
    void logResourcesAndVariablesAnswer204AndReachTheEngine() throws Exception {
        dispatch("se-1", 1);
        activate(WORKER_KEY, "py-1", 0);
        reports.clear();

        assertThat(call("/tasks/se-1/log", WORKER_KEY, "{\"attempt\": 1, \"level\": \"warning\", \"message\": \"slow\"}")
                .getResponse().getStatus()).isEqualTo(204);
        assertThat(call("/tasks/se-1/log", WORKER_KEY, "{\"attempt\": 1, \"message\": \"plain\"}")
                .getResponse().getStatus()).isEqualTo(204);
        assertThat(call("/tasks/se-1/resources", WORKER_KEY,
                "{\"attempt\": 1, \"name\": \"Receipt\", \"url\": \"https://pay.example.com/r/1\"}")
                .getResponse().getStatus()).isEqualTo(204);
        assertThat(call("/tasks/se-1/variables", WORKER_KEY,
                "{\"attempt\": 1, \"variables\": {\"progress\": 50, \"stage\": \"two\"}}")
                .getResponse().getStatus()).isEqualTo(204);

        var warning = (TaskLogEmitted) published.get(0);
        assertThat(warning.messageType()).isEqualTo(io.mateu.workflow.dtos.MessageType.Warning);
        assertThat(warning.message()).isEqualTo("slow");
        assertThat(((TaskLogEmitted) published.get(1)).messageType()).isEqualTo(io.mateu.workflow.dtos.MessageType.Info);
        var resource = (io.mateu.workflow.dtos.events.integration.TaskResourceCreated) published.get(2);
        assertThat(resource.resourceName()).isEqualTo("Receipt");
        assertThat(resource.resourceUrl()).isEqualTo("https://pay.example.com/r/1");
        var update = (TaskStatusChanged) reports.getLast();
        assertThat(update.status()).isEqualTo(TaskStatus.RUNNING);
        assertThat(update.variables()).containsExactly(new Variable("progress", "50"), new Variable("stage", "two"));
        // still the worker's to complete
        assertThat(call("/tasks/se-1/complete", WORKER_KEY, "{\"attempt\": 1}").getResponse().getStatus()).isEqualTo(204);
    }

    @Test
    void malformedOrStaleReportsAreRefusedWithTheCompletionsStatuses() throws Exception {
        assertThat(call("/tasks/nope/log", WORKER_KEY, "{\"attempt\": 1, \"message\": \"x\"}")
                .getResponse().getStatus()).isEqualTo(404);
        dispatch("se-1", 1);
        activate(WORKER_KEY, "py-1", 0);

        assertThat(call("/tasks/se-1/log", WORKER_KEY, "{\"attempt\": 1, \"level\": \"debug\", \"message\": \"x\"}")
                .getResponse().getStatus()).isEqualTo(400);
        assertThat(call("/tasks/se-1/log", WORKER_KEY, "{\"attempt\": 1}").getResponse().getStatus()).isEqualTo(400);
        assertThat(call("/tasks/se-1/resources", WORKER_KEY,
                "{\"attempt\": 1, \"name\": \"x\", \"url\": \"javascript:alert(1)\"}").getResponse().getStatus())
                .isEqualTo(400);
        assertThat(call("/tasks/se-1/variables", WORKER_KEY, "{\"attempt\": 1}").getResponse().getStatus())
                .isEqualTo(400);
        assertThat(call("/tasks/se-1/variables", WORKER_KEY, "{\"variables\": {\"a\": 1}}").getResponse().getStatus())
                .isEqualTo(400);

        dispatch("se-1", 2);
        var stale = call("/tasks/se-1/resources", WORKER_KEY,
                "{\"attempt\": 1, \"name\": \"x\", \"url\": \"https://e.com\"}");
        assertThat(stale.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(stale).path("reason").asText()).isEqualTo("STALE_ATTEMPT");
        assertThat(published).isEmpty();
    }

    /**
     * With namespace isolation on, a caller granted one namespace was served as a worker like anybody the
     * engine API accepts: it was handed the tasks of every namespace's processes, and could answer them.
     */
    @Test
    void aCallerLimitedToSomeNamespacesIsNotServedAsAWorkerUnderIsolation() throws Exception {
        var caller = new java.util.concurrent.atomic.AtomicReference<io.mateu.workflow.security.AuthorizationContext>();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("callers", (io.mateu.workflow.security.CallerResolver) caller::get);
        beans.addBean("namespaces", new io.mateu.workflow.application.services.NamespaceAccess(true,
                beans.getBeanProvider(io.mateu.workflow.application.out.WorkflowDefinitionRepository.class)));
        var controller = new WorkerApiController(service, waiters, properties, apiProperties);
        controller.callerResolver = beans.getBeanProvider(io.mateu.workflow.security.CallerResolver.class);
        controller.namespaceAccess = beans.getBeanProvider(io.mateu.workflow.application.services.NamespaceAccess.class);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
        dispatch("t-billing", 0);
        var activation = "{\"workerId\":\"eve\",\"topics\":[\"payments\"],\"waitMs\":0}";

        caller.set(new io.mateu.workflow.security.AuthorizationContext("eve", List.of(), List.of("namespace:sales")));
        assertThat(call("/activate", ENGINE_KEY, activation).getResponse().getStatus()).isEqualTo(403);
        assertThat(call("/tasks/t-billing/complete", ENGINE_KEY, "{\"attempt\":0,\"variables\":{}}").getResponse().getStatus())
                .isEqualTo(403);
        assertThat(published).isEmpty();

        // A worker credential is a worker whoever else the request is; so is a caller granted every namespace.
        assertThat(call("/activate", WORKER_KEY, activation).getResponse().getStatus()).isEqualTo(200);
        caller.set(new io.mateu.workflow.security.AuthorizationContext("ops", List.of(), List.of("namespace:*")));
        assertThat(call("/tasks/t-billing/complete", ENGINE_KEY, "{\"attempt\":0,\"variables\":{}}").getResponse().getStatus())
                .isLessThan(300);
    }
}
