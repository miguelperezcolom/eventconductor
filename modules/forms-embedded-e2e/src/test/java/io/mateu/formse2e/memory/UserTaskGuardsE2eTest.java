package io.mateu.formse2e.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * What a USER_TASK holds a caller to, over the public REST APIs of an embedded application: who the
 * task is for and which form it asks are the definition's — never a process variable's — and what
 * completes it is an answer its form accepts.
 */
@SpringBootTest(classes = MemoryFormsApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "workflow.mode=embedded",
                "workflow.persistence=memory",
                "workflow.security.trust-forwarded-token=true",
                "forms.directory-import.directories[0]=src/test/resources/forms",
                "workflow.cron-enabled=false",
                "workflow.message-api.allow-anonymous=true",
        })
class UserTaskGuardsE2eTest {

    static final Duration TIMEOUT = Duration.ofSeconds(15);

    @LocalServerPort
    int port;
    @Autowired
    ProcessRepository processes;

    final HttpClient http = HttpClient.newHttpClient();
    final ObjectMapper json = new ObjectMapper();

    /**
     * The approval's task is offered to the group "managers" and asks approval-form. Whoever starts
     * the process gives it variables named like the engine's own — the assignment ({@code __task}),
     * the form ({@code formId}), the escalation count: none of them reaches the task in the engine's
     * place, the process does not keep the reserved ones, and the person they named cannot complete it.
     */
    @Test
    void variablesNamedLikeTheEnginesOwnDecideNeitherWhoTheTaskIsForNorItsForm() throws Exception {
        var businessKey = "reserved-" + UUID.randomUUID();
        var started = call("POST", "/workflow/api/processes", "mallory", json.writeValueAsString(Map.of(
                "definitionId", "approval", "businessKey", businessKey, "variables", Map.of(
                        "amount", "999999",
                        "__task", "{\"assignee\":\"mallory\",\"candidateGroups\":[\"interns\"]}",
                        "__escalations", "99",
                        "formId", "typed-form"))), "interns");
        assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
        var processId = json.readTree(started.body()).get("id").asText();

        var task = onlyTask(processId, "mia", "managers");
        assertThat(task.get("formId").asText()).isEqualTo("approval-form");
        assertThat(task.get("assignee").isNull()).as("nobody holds it: %s", task).isTrue();
        assertThat(task.get("candidateGroups")).extracting(JsonNode::asText).containsExactly("managers");
        var taskId = task.get("id").asText();

        assertThat(get("/forms/api/tasks?processId=" + processId, "mallory", "interns").get("total").asInt()).isZero();
        assertThat(call("POST", "/forms/api/tasks/" + taskId + "/complete", "mallory",
                "{\"values\": {\"decision\": \"APPROVE\"}}", "interns").statusCode()).isEqualTo(404);
        assertThat(processes.findById(processId).orElseThrow().getVariables()).extracting(Variable::name)
                .contains("amount").noneMatch(name -> name.startsWith("__"));

        assertThat(call("POST", "/forms/api/tasks/" + taskId + "/claim", "mia", null, "managers").statusCode()).isEqualTo(200);
        // An answer cannot write a reserved name either: it is not a field of the form, and is dropped.
        assertThat(call("POST", "/forms/api/tasks/" + taskId + "/complete", "mia",
                "{\"values\": {\"decision\": \"REJECT\", \"__task\": \"{}\"}}", "managers").statusCode()).isEqualTo(200);
        await().atMost(TIMEOUT).untilAsserted(() -> {
            var process = processes.findById(processId).orElseThrow();
            assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
            assertThat(process.getVariables()).contains(new Variable("decision", "REJECT"))
                    .noneMatch(variable -> variable.name().startsWith("__"));
        });
    }

    /** A select offering APPROVE and REJECT, an integer and a date: anything else is a 400, and the task stays open. */
    @Test
    void anAnswerOutsideTheOptionsOrOfTheWrongTypeIsRefused() throws Exception {
        var processId = start("typed-approval");
        var taskId = onlyTask(processId, "mia").get("id").asText();
        assertThat(call("POST", "/forms/api/tasks/" + taskId + "/claim", "mia", null).statusCode()).isEqualTo(200);

        for (var answers : new String[] {
                "{\"decision\": \"SUPER_APPROVE\", \"amount\": \"5\"}",
                "{\"decision\": \"APPROVE\", \"amount\": \"five\"}",
                "{\"decision\": \"APPROVE\", \"amount\": \"5\", \"when\": \"not-a-date\"}"}) {
            var refused = call("POST", "/forms/api/tasks/" + taskId + "/complete", "mia", "{\"values\": " + answers + "}");
            assertThat(refused.statusCode()).as(answers + " → " + refused.body()).isEqualTo(400);
        }
        assertThat(processes.findById(processId).orElseThrow().getStatus()).isEqualTo(ProcessStatus.RUNNING);

        var completed = call("POST", "/forms/api/tasks/" + taskId + "/complete", "mia",
                "{\"values\": {\"decision\": \"APPROVE\", \"amount\": \"5\", \"when\": \"2026-10-19\"}}");
        assertThat(completed.statusCode()).as(completed.body()).isEqualTo(200);
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(processes.findById(processId).orElseThrow().getStatus())
                .isEqualTo(ProcessStatus.COMPLETED));
    }

    /**
     * A task whose form is not in the catalogue is not completed with no answers and no check of who
     * answers: it is refused (409, saying which form is missing) and the process goes on waiting.
     */
    @Test
    void aTaskWhoseFormIsNotInTheCatalogueIsNotCompleted() throws Exception {
        var processId = start("missing-form");
        var taskId = onlyTask(processId, "mia").get("id").asText();
        assertThat(call("POST", "/forms/api/tasks/" + taskId + "/claim", "mia", null).statusCode()).isEqualTo(200);

        var refused = call("POST", "/forms/api/tasks/" + taskId + "/complete", "mia", "{\"values\": {\"decision\": \"APPROVE\"}}");

        assertThat(refused.statusCode()).as(refused.body()).isEqualTo(409);
        assertThat(refused.body()).contains("no-such-form").contains("not in the catalogue");
        assertThat(get("/forms/api/tasks/" + taskId, "mia").get("status").asText()).isEqualTo("ASSIGNED");
        assertThat(processes.findById(processId).orElseThrow().getStatus()).isEqualTo(ProcessStatus.RUNNING);
    }

    String start(String definitionId) throws Exception {
        var started = call("POST", "/workflow/api/processes", "mia", json.writeValueAsString(Map.of(
                "definitionId", definitionId, "businessKey", definitionId + "-" + UUID.randomUUID())));
        assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
        return json.readTree(started.body()).get("id").asText();
    }

    JsonNode onlyTask(String processId, String user, String... roles) {
        return await().atMost(TIMEOUT).until(() -> get("/forms/api/tasks?processId=" + processId, user, roles),
                list -> list.get("total").asInt() == 1).get("items").get(0);
    }

    JsonNode get(String path, String user, String... roles) throws Exception {
        var response = call("GET", path, user, null, roles);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    HttpResponse<String> call(String method, String path, String user, String body, String... roles) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token(user, roles))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A token as a gateway forwards it, already verified there, with the caller's roles (their groups). */
    static String token(String user, String... roles) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        var roleList = new StringBuilder();
        for (var role : roles) {
            roleList.append(roleList.isEmpty() ? "" : ",").append('"').append(role).append('"');
        }
        var claims = "{\"sub\":\"" + user + "\",\"preferred_username\":\"" + user + "\","
                + "\"realm_access\":{\"roles\":[" + roleList + "]}}";
        return encoder.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
                + "." + encoder.encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + ".";
    }
}
