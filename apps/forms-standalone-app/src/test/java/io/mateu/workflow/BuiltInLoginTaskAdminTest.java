package io.mateu.workflow;

import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.application.usecases.createtask.CreateTaskUseCase;
import io.mateu.workflow.application.usecases.createtask.CreateTaskCommand;
import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.Variable;
import io.mateu.workflow.dtos.humantasks.HumanTaskAssignment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The app's built-in login is its operator: it holds the task admin roles ({@code forms.tasks.admin-roles}), so it
 * corrects and deletes task records on the Form executions page — given to that login only, never to a forwarded user.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eventconductor.security.enabled=true",
        "eventconductor.security.user=operator",
        "eventconductor.security.password=operator-secret",
        "workflow.security.trust-forwarded-token=true"})
class BuiltInLoginTaskAdminTest {

    static final String BASIC = "Basic " + Base64.getEncoder()
            .encodeToString("operator:operator-secret".getBytes(StandardCharsets.UTF_8));

    @LocalServerPort
    int port;

    @Autowired
    FormRepository forms;

    @Autowired
    FormExecutionRepository executions;

    @Autowired
    CreateTaskUseCase createTask;

    @MockitoBean
    StreamBridge streamBridge;

    final HttpClient http = HttpClient.newHttpClient();

    String taskId;

    @BeforeEach
    void theEngineAsksTheFinanceGroup() {
        when(streamBridge.send(anyString(), any())).thenReturn(true);
        var formId = "approve-" + UUID.randomUUID();
        forms.save(new Form(formId, "Approve the expense", "", List.of(
                new Field("comment", "Comment", FieldDataType.string, FieldStereotype.regular, true, null))));
        var stepExecutionId = UUID.randomUUID().toString();
        var assignment = new HumanTaskAssignment(null, List.of(), List.of("finance"), null, null, null, null);
        createTask.handle(new CreateTaskCommand(stepExecutionId, "process-1", "expenses", "approve", formId, List.of(
                new Variable("formId", formId),
                new Variable(HumanTaskAssignment.VARIABLE, assignment.toJson()))));
        taskId = executions.findAll().stream()
                .filter(task -> stepExecutionId.equals(task.stepExecutionId()))
                .findFirst().orElseThrow().id();
    }

    /** The record as the editor posts it back, set to completed and held by {@code holder}. */
    String corrected(String holder) {
        var task = executions.findById(taskId).orElseThrow();
        return "{\"id\":\"" + taskId + "\",\"formId\":\"" + task.formId() + "\",\"processId\":\"process-1\","
                + "\"stepId\":\"approve\",\"stepExecutionId\":\"" + task.stepExecutionId() + "\","
                + "\"status\":\"COMPLETED\",\"userId\":\"" + holder + "\"}";
    }

    /** The Form executions page as the shell opens it. */
    HttpResponse<String> page(String authorization) throws Exception {
        var body = """
                {"serverSideType":"io.mateu.workflow.infra.in.ui.FormsHome","appState":{},"componentState":{},
                 "parameters":{},"initiatorComponentId":"root","consumedRoute":"","route":"/forms/executions",
                 "actionId":""}
                """;
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/_forms/mateu/v3/sync/forms/executions"))
                .header("Content-Type", "application/json")
                .header("Authorization", authorization)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> executions(String authorization, String route, String actionId, String componentState)
            throws Exception {
        var body = """
                {"serverSideType":"io.mateu.workflow.infra.in.ui.pages.FormExecutions","appState":{},
                 "componentState":%s,"parameters":{},"initiatorComponentId":"crud","consumedRoute":"",
                 "route":"%s","actionId":"%s"}
                """.formatted(componentState, route, actionId);
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/_forms/mateu/v3/sync" + route))
                .header("Content-Type", "application/json")
                .header("Authorization", authorization)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theBuiltInLoginCorrectsAndDeletesATaskRecord() throws Exception {
        var page = page(BASIC);
        assertThat(page.statusCode()).as(page.body()).isEqualTo(200);
        assertThat(page.body()).doesNotContain("Not found").contains("{\"id\":\"delete\"").contains("{\"id\":\"save\"");

        var saved = executions(BASIC, "/forms/executions/" + taskId + "/edit", "save", corrected("operator"));
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        var task = executions.findById(taskId).orElseThrow();
        assertThat(task.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(task.userId()).isEqualTo("operator");

        var deleted = executions(BASIC, "/forms/executions", "delete",
                "{\"crud_selected_items\":[{\"id\":\"" + taskId + "\"}]}");
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(200);
        assertThat(executions.findById(taskId)).isEmpty();
    }

    @Test
    void aForwardedTokenIsNoLoginHere() throws Exception {
        var response = executions("Bearer " + TaskRecordWritesJourneyTest.token("mallory", "ADMIN", "task-admin"),
                "/forms/executions", "delete", "{\"crud_selected_items\":[{\"id\":\"" + taskId + "\"}]}");
        assertThat(response.statusCode()).isEqualTo(401);
        assertThat(executions.findById(taskId)).isPresent();
    }
}
