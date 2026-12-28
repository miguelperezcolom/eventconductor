package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.workflow.application.services.TaskCallers;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.services.TaskAuthorization;
import io.mateu.workflow.application.services.TaskInbox;
import io.mateu.workflow.application.services.TaskActionRefusedException;
import io.mateu.workflow.application.services.TaskNotFoundException;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.TaskCaller;
import io.mateu.workflow.domain.Value;
import io.mateu.workflow.domain.Variable;
import io.mateu.workflow.infra.out.memory.InMemoryFormExecutionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * The Form executions page lists tasks with their variables and answers, so its store is the task store as
 * the person asking may see it: everything for a task admin, and for anyone else what the task lists show.
 */
class FormExecutionsVisibilityTest {

    static final TaskCaller EVE = TaskCaller.of("eve", List.of(), false);
    static final TaskCaller ADMIN = TaskCaller.of("root", List.of("task-admin"), true);

    private final InMemoryFormExecutionRepository repository = new InMemoryFormExecutionRepository();
    private final TaskInbox inbox = new TaskInbox(repository, mock(FormRepository.class), mock(TaskAuthorization.class));

    @BeforeEach
    void setUp() {
        repository.save(task("open").status(FormExecutionStatus.PENDING).build());
        repository.save(task("bobs").status(FormExecutionStatus.ASSIGNED).userId("bob").restricted(true).build());
    }

    private static FormExecution.FormExecutionBuilder task(String id) {
        return FormExecution.builder().id(id).formId("review").variables(List.of(new Variable("salary", "98000")))
                .values(List.of(new Value("comment", "private")));
    }

    @Test
    void aTaskAdminListsReadsAndDeletesEveryTask() {
        var store = new FormExecutions.VisibleTasks(repository, inbox, ADMIN);

        assertThat(store.findAll()).extracting(FormExecution::id).containsExactlyInAnyOrder("open", "bobs");
        assertThat(store.findById("bobs")).isPresent();
        store.deleteAllById(List.of("bobs"));
        assertThat(repository.findById("bobs")).isEmpty();
    }

    @Test
    void anyoneElseGetsOnlyTheTasksTheyMaySeeAndChangesNone() {
        var store = new FormExecutions.VisibleTasks(repository, inbox, EVE);

        assertThat(store.findAll()).extracting(FormExecution::id).containsExactly("open");
        assertThat(store.findById("bobs")).isEmpty();
        assertThatThrownBy(() -> store.save(task("bobs").status(FormExecutionStatus.ASSIGNED).userId("eve").build()))
                .isInstanceOf(TaskNotFoundException.class);
        // A task they may see, even one offered to them, is still not theirs to rewrite or delete: they claim,
        // complete or release it on its own page.
        assertThatThrownBy(() -> store.save(task("open").status(FormExecutionStatus.ASSIGNED).userId("eve").build()))
                .isInstanceOf(TaskActionRefusedException.class);
        assertThatThrownBy(() -> store.deleteAllById(List.of("bobs", "open")))
                .isInstanceOf(TaskActionRefusedException.class);

        assertThat(repository.findById("bobs")).get().extracting(FormExecution::userId).isEqualTo("bob");
        assertThat(repository.findById("open")).get().extracting(FormExecution::userId).isNull();
    }

    @Test
    void aCandidateOrTheAssigneeCannotDeleteAPendingTask() {
        repository.save(task("offered").status(FormExecutionStatus.PENDING).restricted(true)
                .candidateGroups(List.of("finance")).build());
        var candidate = TaskCaller.of("carol", List.of("finance"), false);
        var assignee = TaskCaller.of("bob", List.of(), false);

        assertThat(new FormExecutions.VisibleTasks(repository, inbox, candidate).findById("offered")).isPresent();
        assertThatThrownBy(() -> new FormExecutions.VisibleTasks(repository, inbox, candidate).deleteAllById(List.of("offered")))
                .isInstanceOf(TaskActionRefusedException.class);
        assertThatThrownBy(() -> new FormExecutions.VisibleTasks(repository, inbox, assignee).deleteAllById(List.of("bobs")))
                .isInstanceOf(TaskActionRefusedException.class);
        assertThat(repository.findById("offered")).isPresent();
        assertThat(repository.findById("bobs")).isPresent();
    }

    @Test
    void nobodyCreatesATaskByHandNotEvenAnAdmin() {
        for (var caller : List.of(EVE, ADMIN)) {
            var store = new FormExecutions.VisibleTasks(repository, inbox, caller);
            assertThatThrownBy(() -> store.save(FormExecution.builder().formId("review").status(FormExecutionStatus.PENDING).build()))
                    .isInstanceOf(UnsupportedOperationException.class);
            assertThatThrownBy(() -> store.save(task("forged").status(FormExecutionStatus.PENDING).build()))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
        assertThat(repository.findById("forged")).isEmpty();
    }

    @Test
    void aTaskAdminMayStillCorrectATaskRecord() {
        var store = new FormExecutions.VisibleTasks(repository, inbox, ADMIN);
        store.save(task("bobs").status(FormExecutionStatus.ASSIGNED).userId("carol").restricted(true).build());
        assertThat(repository.findById("bobs")).get().extracting(FormExecution::userId).isEqualTo("carol");
    }

    /** The record on the admin's screen is from before the task was completed: saving it does not bring that back. */
    @Test
    void aCorrectionOfARecordOpenedBeforeTheTaskWasClosedDoesNotOpenItAgain() {
        var store = new FormExecutions.VisibleTasks(repository, inbox, ADMIN);
        var onScreen = store.findById("bobs").orElseThrow();
        store.save(onScreen.withPriority(80));
        assertThat(repository.findById("bobs").orElseThrow().priority()).isEqualTo(80);
        repository.update("bobs", task -> task.withStatus(FormExecutionStatus.COMPLETED)
                .withValues(List.of(new Value("decision", "APPROVE"))));

        assertThatThrownBy(() -> store.save(onScreen.withPriority(90)))
                .isInstanceOf(io.mateu.uidl.UserFacingException.class).hasMessageContaining("closed");

        var after = repository.findById("bobs").orElseThrow();
        assertThat(after.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(after.values()).containsExactly(new Value("decision", "APPROVE"));
        // Opened again, the closed record can be corrected, and stays closed.
        store.save(store.findById("bobs").orElseThrow().withPriority(90));
        assertThat(repository.findById("bobs").orElseThrow()).satisfies(task -> {
            assertThat(task.priority()).isEqualTo(90);
            assertThat(task.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        });
    }

    @Test
    void editAndDeleteAreOfferedToATaskAdminOnly() {
        var candidate = new TaskCallers(() -> new AuthorizationContext("carol", List.of(), List.of("finance")),
                List.of("task-admin"));
        var admin = new TaskCallers(() -> new AuthorizationContext("root", List.of(), List.of("task-admin")),
                List.of("task-admin"));

        var asCandidate = new FormExecutions(repository, inbox, candidate);
        assertThat(asCandidate.canEdit()).isFalse();
        assertThat(asCandidate.canDelete()).isFalse();
        assertThat(asCandidate.canCreate()).isFalse();
        assertThat(asCandidate.canView()).isTrue();

        var asAdmin = new FormExecutions(repository, inbox, admin);
        assertThat(asAdmin.canEdit()).isTrue();
        assertThat(asAdmin.canDelete()).isTrue();
        assertThat(asAdmin.canCreate()).isFalse();
    }

    @Test
    void aTaskAdminsCorrectionNeverPointsTheTaskAtAnotherStep() {
        repository.save(task("answer").status(FormExecutionStatus.PENDING).processId("p-1").stepId("approve")
                .stepExecutionId("se-1").namespace("sales").attempt(2).build());
        var store = new FormExecutions.VisibleTasks(repository, inbox, ADMIN);

        store.save(task("answer").status(FormExecutionStatus.ASSIGNED).userId("carol").formId("other-form")
                .processId("p-2").stepId("pay").stepExecutionId("se-other").namespace("finance").attempt(9).build());

        var saved = repository.findById("answer").orElseThrow();
        assertThat(saved.userId()).isEqualTo("carol");
        assertThat(saved.status()).isEqualTo(FormExecutionStatus.ASSIGNED);
        assertThat(saved.formId()).isEqualTo("review");
        assertThat(saved.processId()).isEqualTo("p-1");
        assertThat(saved.stepId()).isEqualTo("approve");
        assertThat(saved.stepExecutionId()).isEqualTo("se-1");
        assertThat(saved.namespace()).isEqualTo("sales");
        assertThat(saved.attempt()).isEqualTo(2);
    }
}
