package io.mateu.workflow.infra.in;

import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.out.FormsMetrics;
import io.mateu.workflow.application.services.HumanTaskEvents;
import io.mateu.workflow.application.services.TaskActionRefusedException;
import io.mateu.workflow.application.services.TaskAuthorization;
import io.mateu.workflow.application.services.TaskCallers;
import io.mateu.workflow.application.services.TaskInbox;
import io.mateu.workflow.application.services.TaskNotFoundException;
import io.mateu.workflow.application.services.TaskTimeline;
import io.mateu.workflow.application.usecases.claimtask.ClaimTaskUseCase;
import io.mateu.workflow.application.usecases.completetask.CompleteTaskUseCase;
import io.mateu.workflow.application.usecases.gitimport.ImportFormsFromGitUseCase;
import io.mateu.workflow.application.usecases.reassigntask.ReassignTaskUseCase;
import io.mateu.workflow.application.usecases.releasetask.ReleaseTaskUseCase;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.Variable;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.infra.in.mcp.FormsMcpTools;
import io.mateu.workflow.infra.in.rest.TaskInboxController;
import io.mateu.workflow.infra.in.ui.pages.TaskPages;
import io.mateu.workflow.infra.in.ui.security.SignedInUser;
import io.mateu.workflow.infra.out.memory.InMemoryFormExecutionRepository;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The doors a person changes a task through — the REST API, the task's page, the Task inbox page, the Form
 * executions page and the MCP tools — over the same store and the same rules, asked the same things: they must
 * send the process the same answers, and none may change a task its caller does not see.
 */
class TaskSubmissionDoorsTest {

    private final InMemoryFormExecutionRepository tasks = new InMemoryFormExecutionRepository();
    private final List<TaskStatusChanged> replies = new CopyOnWriteArrayList<>();
    private AuthorizationContext caller = new AuthorizationContext("ana", List.of(), List.of());
    private MockedStatic<SignedInUser> signedIn;
    private MockMvc rest;
    private TaskPages pages;
    private FormsMcpTools mcp;

    @BeforeEach
    void setUp() {
        var forms = mock(FormRepository.class);
        var open = new Form("order", "Order", null, List.of(
                new Field("price", "Price", FieldDataType.number, FieldStereotype.regular, false, null),
                new Field("tags", "Tags", FieldDataType.array, FieldStereotype.listBox, false, null),
                new Field("coupon", "Coupon", FieldDataType.string, FieldStereotype.regular, false, null),
                new Field("note", "Note", FieldDataType.string, FieldStereotype.regular, false, null)));
        var directors = mock(Form.class);
        when(directors.id()).thenReturn("directors");
        when(directors.name()).thenReturn("Directors");
        when(directors.fields()).thenReturn(open.fields());
        when(directors.requiredRoles()).thenReturn(List.of("director"));
        when(directors.requiredScopes()).thenReturn(List.of());
        when(forms.findById("order")).thenReturn(Optional.of(open));
        when(forms.findById("directors")).thenReturn(Optional.of(directors));
        when(forms.findAll()).thenReturn(List.of(open, directors));

        var stream = mock(StreamBridge.class);
        when(stream.send(anyString(), any())).thenAnswer(call -> {
            if (call.getArgument(1) instanceof TaskStatusChanged reply) {
                replies.add(reply);
            }
            return true;
        });
        var authorization = new TaskAuthorization(() -> caller, forms);
        ReflectionTestUtils.setField(authorization, "enabled", true);
        var callers = new TaskCallers(() -> caller, List.of("task-admin"), true);
        var inbox = new TaskInbox(tasks, forms, authorization);
        var events = mock(HumanTaskEvents.class);
        var timeline = new TaskTimeline(stream);
        var claim = new ClaimTaskUseCase(tasks, forms, inbox, authorization, events, timeline);
        var release = new ReleaseTaskUseCase(tasks, inbox, events, timeline);
        var complete = new CompleteTaskUseCase(tasks, forms, stream, mock(FormsMetrics.class), authorization, events, inbox);
        rest = MockMvcBuilders.standaloneSetup(new TaskInboxController(inbox, callers, claim, release,
                new ReassignTaskUseCase(tasks, inbox, events, timeline), complete)).build();
        pages = new TaskPages(tasks, forms, stream, complete, authorization, callers, claim, release, inbox);
        mcp = new FormsMcpTools(forms, tasks, mock(ImportFormsFromGitUseCase.class), inbox, callers);
        signedIn = Mockito.mockStatic(SignedInUser.class);
        signedIn.when(() -> SignedInUser.name(any())).thenAnswer(call -> Optional.of(caller.subject()));
    }

    @AfterEach
    void tearDown() {
        signedIn.close();
    }

    private static FormExecution.FormExecutionBuilder task(String id) {
        return FormExecution.builder().id(id).formId("order").processId("p").stepId("s").stepExecutionId("se-" + id)
                .status(FormExecutionStatus.ASSIGNED).userId("ana").attempt(1).variables(List.of()).values(List.of());
    }

    private static HttpRequest request(Map<String, Object> state) {
        var request = mock(HttpRequest.class);
        when(request.getComponentState(Map.class)).thenReturn(state);
        return request;
    }

    private int restCall(String path, String body) throws Exception {
        var call = post("/forms/api/tasks/" + path);
        if (body != null) {
            call.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        return rest.perform(call).andReturn().getResponse().getStatus();
    }

    private Map<String, String> sent() {
        assertThat(replies).hasSize(1);
        var sent = new LinkedHashMap<String, String>();
        replies.getFirst().variables().forEach(v -> sent.put(v.name(), v.value()));
        replies.clear();
        return sent;
    }

    /** A task completed at each door with the same answers, the fields a browser or a client sends as JSON. */
    private Map<String, Map<String, String>> atEachDoor(String json, Map<String, Object> state, Variable... variables) throws Exception {
        var sent = new LinkedHashMap<String, Map<String, String>>();

        tasks.save(task("rest").variables(List.of(variables)).build());
        assertThat(restCall("rest/complete", "{\"values\":" + json + "}")).isEqualTo(200);
        sent.put("REST", sent());

        tasks.save(task("page").variables(List.of(variables)).build());
        pages.completeOnItsPage("page", request(new HashMap<>(state)));
        sent.put("task page", sent());

        tasks.save(task("inbox").variables(List.of(variables)).build());
        var prefixed = new HashMap<String, Object>();
        state.forEach((name, value) -> prefixed.put("inbox__" + name, value));
        pages.completeInTheInbox("inbox", request(prefixed));
        sent.put("inbox page", sent());
        return sent;
    }

    @Test
    void anAmountAndAListReachTheProcessAsTheyWereGivenAtEveryDoor() throws Exception {
        var sent = atEachDoor("{\"price\":12345678.9,\"tags\":[\"VIP\",\"Sea view, balcony\"]}",
                Map.of("price", 12345678.9, "tags", List.of("VIP", "Sea view, balcony")));

        assertThat(sent).allSatisfy((door, variables) -> assertThat(variables)
                .containsEntry("price", "12345678.9").containsEntry("tags", "[\"VIP\",\"Sea view, balcony\"]"));
    }

    /** Over REST the digits are all there to keep; a page's own state has been through a double already. */
    @Test
    void aLongDecimalSentOverRestKeepsItsDigits() throws Exception {
        for (var amount : List.of("123456789012.123456789", "12345678.90", "0.0005", "1.10")) {
            tasks.save(task("t").build());
            assertThat(restCall("t/complete", "{\"values\":{\"price\":" + amount + "}}")).isEqualTo(200);
            assertThat(sent()).containsEntry("price", amount);
        }
    }

    /** A field that opened with the process's value and comes back with none was emptied: the process must know. */
    @Test
    void anEmptiedFieldEmptiesTheVariableAtEveryDoor() throws Exception {
        var emptied = new HashMap<String, Object>();
        emptied.put("coupon", null);
        emptied.put("note", null);

        var sent = atEachDoor("{\"coupon\":null,\"note\":null}", emptied, new Variable("coupon", "SUMMER"));

        // "note" had no value and still has none: nothing is said of it, as before.
        assertThat(sent).allSatisfy((door, variables) -> assertThat(variables).containsExactly(Map.entry("coupon", "")));
    }

    /** A value this engine has no key for was never shown, so nobody emptied it. */
    @Test
    void aFieldThatCouldNotShowItsSealedValueDoesNotEmptyIt() throws Exception {
        tasks.save(task("t").variables(List.of(new Variable("coupon", "ec:enc:v1:other:AAAA"))).build());

        assertThat(restCall("t/complete", "{\"values\":{\"coupon\":null,\"note\":\"x\"}}")).isEqualTo(200);

        assertThat(sent()).containsExactly(Map.entry("note", "x"));
    }

    /**
     * What the caller does not see — a task of another namespace, or of a form that asks for a role they lack —
     * they do not change either, holding its id, holding the task, or being a task admin of somewhere else.
     */
    @Test
    void aTaskTheCallerDoesNotSeeIsNotChangedAtAnyDoor() throws Exception {
        for (var user : List.of(new AuthorizationContext("ana", List.of("namespace:sales"), List.of()),
                new AuthorizationContext("root", List.of("namespace:sales"), List.of("task-admin")))) {
            caller = user;
            for (var holder : new String[] {null, user.subject()}) {
                var status = holder == null ? FormExecutionStatus.PENDING : FormExecutionStatus.ASSIGNED;
                tasks.save(task("elsewhere").namespace("finance").userId(holder).status(status).build());
                tasks.save(task("reserved").formId("directors").userId(holder).status(status).build());
                for (var id : List.of("elsewhere", "reserved")) {
                    var before = tasks.findById(id).orElseThrow();
                    var who = user.subject() + ", " + id + " held by " + holder;

                    assertThat(rest.perform(get("/forms/api/tasks/" + id)).andReturn().getResponse().getStatus()).as(who).isEqualTo(404);
                    assertThat(restCall(id + "/claim", null)).as(who).isEqualTo(404);
                    assertThat(restCall(id + "/release", null)).as(who).isEqualTo(404);
                    assertThat(restCall(id + "/complete", "{\"values\":{\"note\":\"x\"}}")).as(who).isEqualTo(404);
                    assertThat(restCall(id + "/assign", "{\"assignee\":\"" + user.subject() + "\"}")).as(who).isEqualTo(404);

                    pages.completeOnItsPage(id, request(Map.of("note", "x")));
                    pages.claimOnItsPage(id, request(Map.of()));
                    pages.releaseOnItsPage(id, request(Map.of()));
                    pages.completeInTheInbox(id, request(Map.of(id + "__note", "x")));
                    pages.claimInTheInbox(id, request(Map.of()));

                    assertThatThrownBy(() -> pages.saveRecord(before.withPriority(99))).as(who).isInstanceOf(TaskNotFoundException.class);
                    if (user.roles().contains("task-admin")) {
                        pages.deleteRecord(id);
                    } else {
                        assertThatThrownBy(() -> pages.deleteRecord(id)).as(who).isInstanceOf(TaskActionRefusedException.class);
                    }

                    // The MCP tools change no task; they do not show it either.
                    assertThat(mcp.listFormExecutions()).as(who).isEmpty();
                    assertThatThrownBy(() -> mcp.getFormExecution(id)).as(who).hasMessageContaining("not found");

                    assertThat(tasks.findById(id)).as(who).contains(before);
                    assertThat(replies).as(who).isEmpty();
                }
                tasks.deleteAllById(List.of("elsewhere", "reserved"));
            }
        }
    }
}
