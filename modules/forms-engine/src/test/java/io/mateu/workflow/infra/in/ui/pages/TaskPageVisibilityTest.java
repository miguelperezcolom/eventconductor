package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.services.TaskAuthorization;
import io.mateu.workflow.application.services.TaskCallers;
import io.mateu.workflow.application.usecases.claimtask.ClaimTaskUseCase;
import io.mateu.workflow.application.usecases.completetask.CompleteTaskUseCase;
import io.mateu.workflow.application.usecases.releasetask.ReleaseTaskUseCase;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.Value;
import io.mateu.workflow.domain.Variable;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.stream.function.StreamBridge;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Who the task page sends a task to. A task's link travels, so the page applies the rule of the lists and of
 * the REST API to everything it sends — the form it draws and the state behind it: what the task names
 * ({@code TaskVisibility}) and what its form requires ({@code TaskAuthorization}).
 */
class TaskPageVisibilityTest {

    private final FormExecutionRepository executions = mock(FormExecutionRepository.class);
    private final FormRepository forms = mock(FormRepository.class);
    private final TaskAuthorization authorization = mock(TaskAuthorization.class);
    private AuthorizationContext caller;
    private Task page;

    @BeforeEach
    void setUp() {
        page = new Task(executions, forms, mock(StreamBridge.class), mock(CompleteTaskUseCase.class), authorization,
                new TaskCallers(() -> caller, List.of("task-admin")), mock(ClaimTaskUseCase.class),
                mock(ReleaseTaskUseCase.class), null);
        page._taskId = "t-1";
        when(forms.findById("review")).thenReturn(Optional.of(new Form("review", "Salary review", null, List.of(
                new Field("salary", "Salary", FieldDataType.string, FieldStereotype.regular, false, null, List.of(), null, true),
                new Field("comment", "Comment", FieldDataType.string, FieldStereotype.regular, false, null)))));
    }

    /** A task assigned to bob, and so restricted to him. */
    private void bobsTask() {
        when(executions.findById("t-1")).thenReturn(Optional.of(task().status(FormExecutionStatus.ASSIGNED)
                .userId("bob").restricted(true).build()));
    }

    private static FormExecution.FormExecutionBuilder task() {
        return FormExecution.builder().id("t-1").formId("review").status(FormExecutionStatus.PENDING)
                .variables(List.of(new Variable("salary", "98000")))
                .values(List.of(new Value("comment", "underperforming")));
    }

    private String subtitle() {
        return ((io.mateu.uidl.fluent.Form) page.component(null)).subtitle();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> state() {
        return (Map<String, Object>) page.state(null);
    }

    @Test
    void theHolderGetsTheFormAndItsValues() {
        bobsTask();
        caller = new AuthorizationContext("bob", List.of(), List.of());

        assertThat(subtitle()).startsWith("Claimed by bob");
        assertThat(state()).containsEntry("salary", "98000").containsEntry("comment", "underperforming")
                .containsEntry("_taskId", "t-1");
    }

    /** The state is what carries the values: it is not sent to somebody the page itself turns away. */
    @Test
    void somebodyElsesTaskSendsNeitherTheFormNorItsValues() {
        bobsTask();
        for (var somebody : new AuthorizationContext[] {new AuthorizationContext("eve", List.of(), List.of()), null}) {
            caller = somebody;

            assertThat(subtitle()).isEqualTo("This task is not offered to you.");
            assertThat(state()).containsOnlyKeys("_taskId");
        }
    }

    @Test
    void aTaskAdminSeesIt() {
        bobsTask();
        caller = new AuthorizationContext("root", List.of(), List.of("task-admin"));

        assertThat(state()).containsEntry("salary", "98000");
    }

    /** The form's requiredRoles/requiredScopes apply on the page as they do in the lists and over REST. */
    @Test
    void aTaskOfAFormTheCallerMayNotWorkOnIsNotShownToThem() {
        when(executions.findById("t-1")).thenReturn(Optional.of(task().build()));
        when(authorization.enabled()).thenReturn(true);
        caller = new AuthorizationContext("eve", List.of(), List.of());

        when(authorization.permittedFormIds()).thenReturn(Set.of("another-form"));
        assertThat(subtitle()).isEqualTo("This task is not offered to you.");
        assertThat(state()).containsOnlyKeys("_taskId");

        when(authorization.permittedFormIds()).thenReturn(Set.of("review"));
        assertThat(subtitle()).startsWith("Unassigned");
        assertThat(state()).containsEntry("salary", "98000");
    }

    /** A task that does not exist reads like one that is not theirs — and neither is a server error. */
    @Test
    void aTaskThatDoesNotExistIsNotOfferedEither() {
        when(executions.findById("t-1")).thenReturn(Optional.empty());
        caller = new AuthorizationContext("eve", List.of(), List.of());

        assertThat(subtitle()).isEqualTo("This task is not offered to you.");
        assertThat(state()).containsOnlyKeys("_taskId");
        assertThat(page.validations()).isEmpty();
    }

    /** The form was never imported, or was removed while the task was open: the page says so. */
    @Test
    void aTaskWhoseFormIsNotInTheCatalogueSaysSo() {
        when(executions.findById("t-1")).thenReturn(Optional.of(task().formId("gone").build()));
        when(forms.findById("gone")).thenReturn(Optional.empty());
        caller = new AuthorizationContext("eve", List.of(), List.of());

        assertThat(subtitle()).contains("'gone'").contains("not in the catalogue");
        assertThat(state()).containsOnlyKeys("_taskId");
        assertThat(page.validations()).isEmpty();
    }
}
