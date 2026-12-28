package io.mateu.formse2e.support;

import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * What people answer in their tasks and what the process gets, over the real REST API of an embedded application
 * whose requests each keep one persistence context (Spring's {@code open-in-view}, on by default).
 */
public abstract class AbstractTaskAnswersJourney {

    private static final Duration SOON = Duration.ofSeconds(30);

    @LocalServerPort
    private int port;
    @Autowired
    private ProcessRepository processes;
    @Autowired
    private FormExecutionRepository tasks;
    @Autowired
    private ProcessUpstreamEventUseCase upstream;
    @Autowired
    private JdbcTemplate jdbc;

    private final HttpClient http = HttpClient.newHttpClient();

    private String start(Variable... variables) {
        var key = "order-" + UUID.randomUUID();
        upstream.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("order-review", key, List.of(variables))));
        return await().atMost(SOON).until(() -> processes.findByBusinessKey(key).map(p -> p.id()).orElse(null), Objects::nonNull);
    }

    private List<FormExecution> tasksOf(String processId) {
        return tasks.findAll().stream().filter(t -> processId.equals(t.processId())).toList();
    }

    private String taskHeldByAna(String processId) throws Exception {
        var id = await().atMost(SOON).until(() -> tasksOf(processId), found -> found.size() == 1).getFirst().id();
        assertThat(post(id + "/claim", "ana", null).statusCode()).isEqualTo(200);
        return id;
    }

    private String variable(String processId, String name) {
        return processes.findById(processId).orElseThrow().getVariables().stream()
                .filter(v -> v.name().equals(name)).map(v -> v.value()).findFirst().orElse(null);
    }

    private void ended(String processId) {
        await().atMost(SOON).untilAsserted(() -> assertThat(processes.findById(processId).orElseThrow().getStatus())
                .isEqualTo(ProcessStatus.COMPLETED));
    }

    private HttpResponse<String> post(String path, String user, String body, String... roles) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/forms/api/tasks/" + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + AbstractEmbeddedFormsJourney.token(user, roles))
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theProcessGetsAnAmountAListAndAnEmptiedFieldAsTheyWereAnswered() throws Exception {
        var process = start(new Variable("coupon", "SUMMER"));
        var id = taskHeldByAna(process);

        var answer = post(id + "/complete", "ana", "{\"values\": {\"price\": 123456789012.123456789, \"qty\": 3,"
                + "\"tags\": [\"VIP\", \"Sea view, balcony\"], \"coupon\": null}}");

        assertThat(answer.statusCode()).as(answer.body()).isEqualTo(200);
        ended(process);
        assertThat(variable(process, "price")).isEqualTo("123456789012.123456789");
        assertThat(variable(process, "qty")).isEqualTo("3");
        assertThat(variable(process, "tags")).isEqualTo("[\"VIP\",\"Sea view, balcony\"]");
        assertThat(variable(process, "coupon")).isNullOrEmpty();
    }

    /** Whichever wins, a process that has its answer has its task completed, with that answer. */
    @Test
    void aReassignmentAtTheSameTimeAsACompletionDoesNotOpenTheTaskAgain() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 40; round++) {
                var process = start();
                var id = taskHeldByAna(process);
                var gate = new CyclicBarrier(2);
                var delay = round % 10;
                var completion = pool.submit(() -> {
                    gate.await(30, TimeUnit.SECONDS);
                    return post(id + "/complete", "ana", "{\"values\": {\"note\": \"ok\"}}");
                });
                var reassignment = pool.submit(() -> {
                    gate.await(30, TimeUnit.SECONDS);
                    Thread.sleep(delay);
                    return post(id + "/assign", "root", "{\"assignee\": \"bea\"}", "task-admin");
                });
                var completed = completion.get(60, TimeUnit.SECONDS).statusCode();
                reassignment.get(60, TimeUnit.SECONDS);
                var task = tasks.findById(id).orElseThrow();
                if (completed == 200) {
                    ended(process);
                    assertThat(task.isOpen()).as("round %d: %s", round, task).isFalse();
                    assertThat(task.values()).extracting(v -> v.value()).containsExactly("ok");
                } else {
                    // Refused, or not even shown to Ana any more: it is Bea's now, and nobody has answered it.
                    assertThat(completed).isIn(404, 409);
                    assertThat(task.userId()).isEqualTo("bea");
                    assertThat(processes.findById(process).orElseThrow().getStatus()).isNotEqualTo(ProcessStatus.COMPLETED);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** Two tabs, two answers, at once: the record and the process have the same one. */
    @Test
    void twoSubmissionsAtOnceLeaveTheRecordAndTheProcessInAgreement() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 40; round++) {
                var process = start();
                var id = taskHeldByAna(process);
                var gate = new CyclicBarrier(2);
                var calls = new ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
                for (var note : List.of("first", "second")) {
                    calls.add(pool.submit(() -> {
                        gate.await(30, TimeUnit.SECONDS);
                        return post(id + "/complete", "ana", "{\"values\": {\"note\": \"" + note + "\"}}");
                    }));
                }
                for (var call : calls) {
                    assertThat(call.get(60, TimeUnit.SECONDS).statusCode()).isIn(200, 409);
                }
                ended(process);
                var record = tasks.findById(id).orElseThrow();
                assertThat(record.isOpen()).isFalse();
                assertThat(record.values()).extracting(v -> v.value()).as("round %d", round)
                        .containsExactly(variable(process, "note"));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** A node that stops between opening the task and marking the request as sent: the outbox sends it again. */
    @Test
    void aRequestTheOutboxSendsAgainOpensNoSecondTask() {
        var process = start();
        var task = await().atMost(SOON).until(() -> tasksOf(process), found -> found.size() == 1).getFirst();
        var row = jdbc.queryForList("select id, message_type, payload from outbox_message_entity").stream()
                .filter(r -> String.valueOf(r.get("payload")).contains(task.stepExecutionId()))
                .filter(r -> String.valueOf(r.get("message_type")).contains("TaskExecutionRequested"))
                .map(r -> r.get("id")).toList();
        assertThat(row).hasSize(1);
        awaitSent(row.getFirst());

        jdbc.update("update outbox_message_entity set status = 'Pending' where id = ?", row.getFirst());
        awaitSent(row.getFirst());

        assertThat(tasksOf(process)).extracting(FormExecution::id).containsExactly(task.id());
    }

    private void awaitSent(Object rowId) {
        await().atMost(SOON).until(() -> "Sent".equals(
                jdbc.queryForObject("select status from outbox_message_entity where id = ?", String.class, rowId)));
    }
}
