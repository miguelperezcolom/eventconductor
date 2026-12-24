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
 * A task offered to a group, through the UI as the browser drives it: its candidates work it on its own page
 * (claim, release, complete), and the Form executions page changes or deletes its record for a task admin only —
 * whatever the request names: the toolbar's delete, a row's delete, a save, an inline row edit, a create.
 *
 * <p>Who the caller is, and their roles, come from a forwarded token, as behind a gateway that verified it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "workflow.security.trust-forwarded-token=true")
class TaskRecordWritesJourneyTest {

    static final String HOME = "io.mateu.workflow.infra.in.ui.FormsHome";
    static final String TASK_PAGE = "io.mateu.workflow.infra.in.ui.pages.Task";
    static final String EXECUTIONS = "io.mateu.workflow.infra.in.ui.pages.FormExecutions";
    static final String EXECUTIONS_ROUTE = "/forms/executions";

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

    @Test
    void theCandidatesWorkTheTaskOnItsPage() throws Exception {
        // Not a candidate: nothing to take.
        taskAction("claim", "mallory", "sales");
        assertThat(task().userId()).isNull();

        taskAction("claim", "carol", "finance");
        assertThat(task().userId()).isEqualTo("carol");
        assertThat(task().status()).isEqualTo(FormExecutionStatus.ASSIGNED);

        taskAction("release", "carol", "finance");
        assertThat(task().userId()).isNull();
        assertThat(task().status()).isEqualTo(FormExecutionStatus.PENDING);

        taskAction("claim", "erin", "finance");
        taskAction("complete", "erin", "finance", "\"comment\":\"approved\"");
        var done = task();
        assertThat(done.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(done.userId()).isEqualTo("erin");
    }

    @Test
    void theExecutionsPageOffersACandidateNoWayToChangeOrDeleteTheRecord() throws Exception {
        var listing = navigate(EXECUTIONS_ROUTE, "carol", "finance");
        assertThat(listing.body()).contains("FormExecutions");
        // What the crud advertises: no delete, no edit, no save, no create for a candidate.
        assertThat(listing.body()).doesNotContain("{\"id\":\"delete\"").doesNotContain("{\"id\":\"edit\"")
                .doesNotContain("{\"id\":\"save\"").doesNotContain("{\"id\":\"create\"");

        var adminListing = navigate(EXECUTIONS_ROUTE, "ada", "task-admin");
        assertThat(adminListing.body()).contains("{\"id\":\"delete\"").contains("{\"id\":\"save\"")
                .doesNotContain("{\"id\":\"create\"");
    }

    @Test
    void aCandidateCannotDeleteThePendingTaskWhateverTheRequestNames() throws Exception {
        var row = "{\"id\":\"" + taskId + "\"}";
        // The toolbar's bulk delete, with the selection the grid posts.
        refused("delete", "carol", "{\"crud_selected_items\":[" + row + "]}", "{}", "finance");
        // A row's delete, with the row in the initiator's state.
        refused("delete", "carol", "{}",
                "{\"initiatorState\":{\"crud_selected_items\":[" + row + "]}}", "finance");
        // The assignee is no different.
        taskAction("claim", "carol", "finance");
        refused("delete", "carol", "{\"crud_selected_items\":[" + row + "]}", "{}", "finance");

        assertThat(executions.findById(taskId)).isPresent();
    }

    @Test
    void aCandidateCannotRewriteTheRecordOrCreateOne() throws Exception {
        var before = task();
        var forged = "{\"id\":\"" + taskId + "\",\"formId\":\"" + before.formId() + "\",\"processId\":\"process-1\","
                + "\"stepId\":\"approve\",\"stepExecutionId\":\"" + before.stepExecutionId() + "\","
                + "\"status\":\"COMPLETED\",\"userId\":\"carol\"}";
        refused("save", "carol", forged, "{}", "finance");
        refused("update-row", "carol", "{}",
                "{\"row\":" + forged + ",\"_rowNumber\":0}", "finance");
        refused("update-row", "carol", "{\"row\":" + forged + "}", "{}", "finance");

        var after = task();
        assertThat(after.status()).isEqualTo(FormExecutionStatus.PENDING);
        assertThat(after.userId()).isNull();

        var count = executions.findAll().size();
        refused("create", "carol", "{\"formId\":\"" + before.formId() + "\",\"status\":\"PENDING\"}", "{}",
                "finance");
        assertThat(executions.findAll()).hasSize(count);
    }

    @Test
    void aTaskAdminDeletesIt() throws Exception {
        var response = executionsAction("delete", "ada",
                "{\"crud_selected_items\":[{\"id\":\"" + taskId + "\"}]}", "{}", "task-admin");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(executions.findById(taskId)).isEmpty();
    }

    /** A write the page does not offer this caller: refused outright (403), never reaching the store. */
    void refused(String actionId, String user, String componentState, String parameters, String... roles)
            throws Exception {
        var response = executionsAction(actionId, user, componentState, parameters, roles);
        assertThat(response.statusCode()).as(actionId + ": " + response.body()).isEqualTo(403);
    }

    FormExecution task() {
        return executions.findById(taskId).orElseThrow();
    }

    HttpResponse<String> navigate(String route, String user, String... roles) throws Exception {
        var response = post(route, user, """
                {"serverSideType":"%s","appState":{},"componentState":{},"parameters":{},
                 "initiatorComponentId":"root","consumedRoute":"","route":"%s","actionId":""}
                """.formatted(HOME, route), roles);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response;
    }

    HttpResponse<String> taskAction(String actionId, String user, String role, String... values) throws Exception {
        var state = new StringBuilder("{\"_taskId\":\"" + taskId + "\"");
        for (var value : values) {
            state.append(',').append(value);
        }
        state.append('}');
        var route = "/forms/task/" + taskId;
        return post(route, user, """
                {"serverSideType":"%s","appState":{},"componentState":%s,"parameters":{},
                 "initiatorComponentId":"task","consumedRoute":"","route":"%s","actionId":"%s"}
                """.formatted(TASK_PAGE, state, route, actionId), role);
    }

    /** What the executions page sends for one of its actions, as a crafted request could send it too. */
    HttpResponse<String> executionsAction(String actionId, String user, String componentState, String parameters,
                                          String... roles) throws Exception {
        var response = post(EXECUTIONS_ROUTE, user, """
                {"serverSideType":"%s","appState":{},"componentState":%s,"parameters":%s,
                 "initiatorComponentId":"crud","consumedRoute":"","route":"%s","actionId":"%s"}
                """.formatted(EXECUTIONS, componentState, parameters, EXECUTIONS_ROUTE, actionId), roles);
        return response;
    }

    HttpResponse<String> post(String route, String user, String body, String... roles) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/_forms/mateu/v3/sync" + route))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token(user, roles))
                .POST(HttpRequest.BodyPublishers.ofString(body));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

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
