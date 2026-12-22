package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.ProcessesHttp;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The processes REST API end to end on the in-memory engine: a process is started, read, listed,
 * retried after it fails and another cancelled mid-flight — all over HTTP, through the real use cases.
 */
class ProcessRestApiE2eTest extends AbstractE2eTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Autowired ProcessOperationsService processOperationsService;

    @Test
    void startsListsRetriesAndCancelsProcessesOverHttp() throws Exception {
        var http = new ProcessesHttp(processOperationsService);
        worker.on("flaky", TestWorker.fail());

        // Start: 201 with a Location, and the same key again is the same process (200).
        var started = http.start("{\"definitionId\": \"retry\", \"businessKey\": \"rest-mem-1\", \"variables\": {\"amount\": 12}}");
        assertThat(started.getStatus()).isEqualTo(201);
        var id = ProcessesHttp.json(started).path("id").asText();
        assertThat(started.getHeader("Location")).isEqualTo("/workflow/api/processes/" + id);
        var again = http.start("{\"definitionId\": \"retry\", \"businessKey\": \"rest-mem-1\"}");
        assertThat(again.getStatus()).isEqualTo(200);
        assertThat(ProcessesHttp.json(again).path("id").asText()).isEqualTo(id);
        assertThat(http.getWithoutKey("/" + id).getStatus()).isEqualTo(401);

        // It fails (retries exhausted) — read over HTTP, listed by status and definition.
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(id)).isEqualTo("ERROR"));
        assertThat(ProcessesHttp.json(http.get("/" + id + "/variables")).path("amount").asText()).isEqualTo("12");
        var listed = ProcessesHttp.json(http.get("?definitionId=retry&status=ERROR&size=10&businessKey=rest-mem-1"));
        assertThat(listed.path("totalElements").asLong()).isEqualTo(1);
        assertThat(listed.path("content").get(0).path("businessKey").asText()).isEqualTo("rest-mem-1");
        var flaky = java.util.stream.StreamSupport.stream(ProcessesHttp.json(http.get("/" + id + "/steps")).spliterator(), false)
                .filter(step -> "flaky".equals(step.path("stepId").asText())).findFirst().orElseThrow();
        assertThat(flaky.path("status").asText()).isEqualTo("ERROR");

        // A process that is not stopped cannot be restarted; this one can be retried — and now succeeds.
        assertThat(http.post("/" + id + "/pause").getStatus()).isEqualTo(409);
        worker.on("flaky", TestWorker.succeed());
        assertThat(http.post("/" + id + "/retry").getStatus()).isEqualTo(202);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(id)).isEqualTo("COMPLETED"));
        assertThat(http.post("/" + id + "/retry").getStatus()).isEqualTo(409);

        // Cancel one in flight.
        worker.on("wait", TestWorker.deferForever());
        var inFlight = ProcessesHttp.json(http.start("{\"definitionId\": \"cancel\", \"businessKey\": \"rest-mem-2\"}")).path("id").asText();
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(inFlight)).isEqualTo("RUNNING"));
        assertThat(http.post("/" + inFlight + "/cancel").getStatus()).isEqualTo(202);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(inFlight)).isEqualTo("CANCELLED"));
        assertThat(worker.invocationsOf("next")).isZero();

        assertThat(http.get("/no-such-process").getStatus()).isEqualTo(404);
        assertThat(ProcessesHttp.json(http.get("?q=rest-mem&size=10")).path("totalElements").asLong()).isEqualTo(2);
    }

    /**
     * A PROCESS step finds its child by the key {@code parent:<its execution>} and by nothing else, so a
     * caller who started a process under that key had the step take it for the child: the real child never
     * started and the step waited for good. The namespace is the engine's.
     */
    @Test
    void aCallerMayNotStartAProcessUnderTheKeyOfAPROCESSStepsChild() throws Exception {
        var http = new ProcessesHttp(processOperationsService);
        worker.on("child-work", TestWorker.succeed());
        createProcess("parent-flow", "api-child-key-parent");
        var spawn = step("api-child-key-parent", "spawn-child");

        for (var key : List.of("parent:" + spawn.getId(), "parent:" + spawn.getId() + "#2", "PARENT:anything")) {
            var refused = http.start("{\"definitionId\": \"cancel\", \"businessKey\": \"" + key + "\"}");
            assertThat(refused.getStatus()).as(key).isEqualTo(400);
            assertThat(refused.getContentAsString()).contains("parent:");
        }
        // The step's own child is untouched by any of it.
        assertThat(process("parent:" + spawn.getId()).getWorkflowDefinitionId()).isEqualTo("child-flow");
        assertThat(processRepository.findByBusinessKey("PARENT:anything")).isEmpty();
    }

    /** What cannot be used is the caller's mistake, said as one (400) — each of these used to be a 500, or accepted. */
    @Test
    void unusableInputIsRefusedAsABadRequest() throws Exception {
        var http = new ProcessesHttp(processOperationsService);
        worker.on("wait", TestWorker.deferForever());

        // A variable without a name, a NUL in the key or in a value: no process is started.
        for (var body : List.of(
                "{\"definitionId\": \"cancel\", \"businessKey\": \"api-bad-input\", \"variables\": {\"\": \"x\"}}",
                "{\"definitionId\": \"cancel\", \"businessKey\": \"api-bad-input\", \"variables\": {\" \": \"x\"}}",
                "{\"definitionId\": \"cancel\", \"businessKey\": \"api-bad-input\", \"variables\": {\"a\": \"x\\u0000y\"}}",
                "{\"definitionId\": \"cancel\", \"businessKey\": \"api-bad\\u0000input\"}")) {
            assertThat(http.start(body).getStatus()).as(body).isEqualTo(400);
        }
        assertThat(processRepository.findByBusinessKey("api-bad-input")).isEmpty();

        var id = ProcessesHttp.json(http.start("{\"definitionId\": \"cancel\", \"businessKey\": \"api-bad-ops\"}")).path("id").asText();
        var waiting = step("api-bad-ops", "wait").getId();
        for (var request : List.of(
                List.of("/variables", "{\"reason\": \"r\", \"remove\": [null]}"),
                List.of("/variables", "{\"reason\": \"r\", \"remove\": [\" \"]}"),
                List.of("/variables", "{\"reason\": \"r\", \"set\": {\"a\": \"x\\u0000y\"}}"),
                List.of("/migrate", "{\"reason\": \"r\", \"targetVersion\": 1, \"variableMapping\": {\"a\": null}}"),
                List.of("/steps/" + waiting + "/complete", "{\"reason\": \"r\", \"variables\": {\"\": \"x\"}}"),
                List.of("/steps/" + waiting + "/complete", "{\"reason\": \"r\", \"variables\": {\"a\": \"x\\u0000y\"}}"))) {
            var answer = http.post("/" + id + request.get(0), request.get(1));
            assertThat(answer.getStatus()).as(request.toString()).isEqualTo(400);
        }
        assertThat(step("api-bad-ops", "wait").getStatus()).isEqualTo(io.mateu.workflow.domain.aggregates.StepExecutionStatus.PENDING);
        assertThat(process("api-bad-ops").getVariables()).isEmpty();
    }

    @Test
    void stepsListForEachIterationsAndLoopPassesWithTheirPlace() throws Exception {
        var http = new ProcessesHttp(processOperationsService);
        worker.on("poll", (req, cb, n) -> cb.complete(List.of(TestWorker.var("paymentStatus", n < 2 ? "PENDING" : "SETTLED"))));

        var each = ProcessesHttp.json(http.start("{\"definitionId\": \"foreach-rooms\", \"businessKey\": \"rest-fe-1\","
                + " \"variables\": {\"rooms\": \"[\\\"101\\\",\\\"102\\\"]\"}}")).path("id").asText();
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(each)).isEqualTo("COMPLETED"));
        var reserve = java.util.stream.StreamSupport.stream(ProcessesHttp.json(http.get("/" + each + "/steps")).spliterator(), false)
                .filter(step -> "reserve".equals(step.path("stepId").asText())).toList();
        assertThat(reserve).hasSize(3);
        var container = reserve.stream().filter(step -> step.path("parentExecutionId").isNull()).findFirst().orElseThrow();
        assertThat(reserve.stream().filter(step -> container.path("id").asText().equals(step.path("parentExecutionId").asText()))
                .map(step -> step.path("itemIndex").asInt())).containsExactlyInAnyOrder(0, 1);

        var poll = ProcessesHttp.json(http.start("{\"definitionId\": \"repeat-poll\", \"businessKey\": \"rest-rp-1\"}")).path("id").asText();
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(poll)).isEqualTo("COMPLETED"));
        var passes = java.util.stream.StreamSupport.stream(ProcessesHttp.json(http.get("/" + poll + "/steps")).spliterator(), false)
                .filter(step -> "poll".equals(step.path("stepId").asText())).toList();
        assertThat(passes).extracting(step -> step.path("iteration").asInt() + ":" + step.path("superseded").asBoolean())
                .containsExactlyInAnyOrder("0:true", "1:false");
    }

    /**
     * The text search reads "name businessKey", and a process without a business key had the word "null"
     * there: in memory (and on MongoDB) searching for "null", or "ull", listed every process started without
     * a key. JPA, which reads the column, never did.
     */
    @Test
    void theTextSearchDoesNotMatchTheWordNullOnAProcessWithoutABusinessKey() throws Exception {
        var http = new ProcessesHttp(processOperationsService);
        var keyless = ProcessesHttp.json(http.start("{\"definitionId\": \"sequential-3\"}")).path("id").asText();

        var found = ProcessesHttp.json(http.get("?q=null&size=500"));

        assertThat(found.path("content")).noneMatch(row -> keyless.equals(row.path("id").asText()));
        assertThat(ProcessesHttp.json(http.get("?q=Sequential&size=500")).path("content"))
                .anyMatch(row -> keyless.equals(row.path("id").asText()));
    }
}
