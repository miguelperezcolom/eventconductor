package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.ProcessesHttp;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The processes REST API end to end on the durable path (embedded + JPA on H2): the start commits
 * through the real store, the process runs through the outbox relay, and the retry and the cancel the
 * API accepts (202) are carried out asynchronously — so every outcome is awaited, read back over HTTP.
 */
class ProcessRestApiJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired ProcessOperationsService processOperationsService;

    @Test
    void startsListsRetriesAndCancelsProcessesOverHttp() throws Exception {
        var http = new ProcessesHttp(processOperationsService);
        worker.on("flaky", TestWorker.fail());

        // Start: 201 with a Location, and the same key again is the same process (200).
        var started = http.start("{\"definitionId\": \"retry\", \"businessKey\": \"rest-jpa-1\", \"variables\": {\"amount\": 12}}");
        assertThat(started.getStatus()).isEqualTo(201);
        var id = ProcessesHttp.json(started).path("id").asText();
        assertThat(started.getHeader("Location")).isEqualTo("/workflow/api/processes/" + id);
        var again = http.start("{\"definitionId\": \"retry\", \"businessKey\": \"rest-jpa-1\"}");
        assertThat(again.getStatus()).isEqualTo(200);
        assertThat(ProcessesHttp.json(again).path("id").asText()).isEqualTo(id);
        assertThat(http.getWithoutKey("/" + id).getStatus()).isEqualTo(401);

        // It fails (retries exhausted) — read over HTTP, listed by status and definition.
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(id)).isEqualTo("ERROR"));
        assertThat(ProcessesHttp.json(http.get("/" + id + "/variables")).path("amount").asText()).isEqualTo("12");
        var listed = ProcessesHttp.json(http.get("?definitionId=retry&status=ERROR&size=10&businessKey=rest-jpa-1"));
        assertThat(listed.path("totalElements").asLong()).isEqualTo(1);
        assertThat(listed.path("content").get(0).path("businessKey").asText()).isEqualTo("rest-jpa-1");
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
        var inFlight = ProcessesHttp.json(http.start("{\"definitionId\": \"cancel\", \"businessKey\": \"rest-jpa-2\"}")).path("id").asText();
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(inFlight)).isEqualTo("RUNNING"));
        assertThat(http.post("/" + inFlight + "/cancel").getStatus()).isEqualTo(202);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(http.status(inFlight)).isEqualTo("CANCELLED"));
        assertThat(worker.invocationsOf("next")).isZero();

        assertThat(http.get("/no-such-process").getStatus()).isEqualTo(404);
        assertThat(ProcessesHttp.json(http.get("?q=rest-jpa&size=10")).path("totalElements").asLong()).isEqualTo(2);
    }

    /**
     * "A retried request never starts a second process" has to hold for requests that arrive together too.
     * Each finds the key free and creates; the store's unique key lets one commit, and the others used to
     * surface that as a 500. They are answered like the retries they amount to: 200, with the one process.
     */
    @Test
    void startsThatArriveTogetherWithOneBusinessKeyAreOneProcessAndNoErrors() throws Exception {
        var http = new ProcessesHttp(processOperationsService);
        worker.on("wait", TestWorker.deferForever());

        var answers = together(12, i -> {
            var answer = http.start("{\"definitionId\": \"cancel\", \"businessKey\": \"rest-jpa-race\", \"variables\": {\"n\": " + i + "}}");
            return answer.getStatus() + " " + ProcessesHttp.json(answer).path("id").asText();
        });

        var id = process("rest-jpa-race").getId();
        assertThat(answers).filteredOn(answer -> answer.equals("201 " + id)).hasSize(1);
        assertThat(answers).filteredOn(answer -> answer.equals("200 " + id)).hasSize(11);
        assertThat(processRepository.findAllByBusinessKey("rest-jpa-race")).hasSize(1);
    }

    /** And when the key went to a process of another definition, the losers are told so (409), as a later request is. */
    @Test
    void startsThatArriveTogetherForTwoDefinitionsWithOneKeyAreOneProcessAndConflicts() throws Exception {
        var http = new ProcessesHttp(processOperationsService);
        worker.on("wait", TestWorker.deferForever());
        worker.on("flaky", TestWorker.deferForever());

        var answers = together(12, i -> {
            var definition = i % 2 == 0 ? "cancel" : "retry";
            return http.start("{\"definitionId\": \"" + definition + "\", \"businessKey\": \"rest-jpa-race-2\"}").getStatus()
                    + " " + definition;
        });

        var winner = process("rest-jpa-race-2").getWorkflowDefinitionId();
        var loser = winner.equals("cancel") ? "retry" : "cancel";
        assertThat(answers).filteredOn(answer -> answer.equals("201 " + winner)).hasSize(1);
        assertThat(answers).filteredOn(answer -> answer.equals("200 " + winner)).hasSize(5);
        assertThat(answers).filteredOn(answer -> answer.equals("409 " + loser)).hasSize(6);
        assertThat(processRepository.findAllByBusinessKey("rest-jpa-race-2")).hasSize(1);
    }

    private interface Request {
        String send(int i) throws Exception;
    }

    /** Runs {@code count} requests released at the same instant, each on a thread of its own. */
    private static java.util.List<String> together(int count, Request request) throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(count);
        try {
            var gate = new java.util.concurrent.CountDownLatch(1);
            var pending = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < count; i++) {
                int n = i;
                pending.add(pool.submit(() -> {
                    gate.await();
                    return request.send(n);
                }));
            }
            gate.countDown();
            var answers = new java.util.ArrayList<String>();
            for (var answer : pending) {
                answers.add(answer.get(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            return answers;
        } finally {
            pool.shutdownNow();
        }
    }
}
