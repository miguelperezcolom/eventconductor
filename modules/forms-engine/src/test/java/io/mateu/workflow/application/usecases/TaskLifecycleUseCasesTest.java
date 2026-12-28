package io.mateu.workflow.application.usecases;

import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.out.FormsMetrics;
import io.mateu.workflow.application.services.HumanTaskEvents;
import io.mateu.workflow.application.services.TaskActionRefusedException;
import io.mateu.workflow.application.services.TaskAuthorization;
import io.mateu.workflow.application.services.TaskInbox;
import io.mateu.workflow.application.services.TaskNotFoundException;
import io.mateu.workflow.application.services.TaskTimeline;
import io.mateu.workflow.application.usecases.claimtask.ClaimTaskUseCase;
import io.mateu.workflow.application.usecases.completetask.CompleteTaskCommand;
import io.mateu.workflow.application.usecases.completetask.CompleteTaskUseCase;
import io.mateu.workflow.application.usecases.escalatetask.EscalateTaskUseCase;
import io.mateu.workflow.application.usecases.reassigntask.ReassignTaskUseCase;
import io.mateu.workflow.application.usecases.releasetask.ReleaseTaskUseCase;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.TaskCaller;
import io.mateu.workflow.domain.TaskQuery;
import io.mateu.workflow.domain.Value;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.events.integration.HumanTaskChanged;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.humantasks.HumanTaskAssignment;
import io.mateu.workflow.dtos.humantasks.HumanTaskEscalationRequested;
import io.mateu.workflow.infra.out.memory.InMemoryFormExecutionRepository;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.stream.function.StreamBridge;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A task's life after it is created — claimed, released, reassigned, escalated, completed — over the
 * in-memory store, with the rules of {@code TaskVisibility} and the form's own requirements applied.
 */
class TaskLifecycleUseCasesTest {

    static final TaskCaller ALICE = TaskCaller.of("alice", List.of(), false);
    static final TaskCaller CAROL = TaskCaller.of("carol", List.of("finance"), false);
    static final TaskCaller MALLORY = TaskCaller.of("mallory", List.of(), false);
    static final TaskCaller ADMIN = TaskCaller.of("root", List.of("task-admin"), true);

    InMemoryFormExecutionRepository repository;
    FormRepository formRepository;
    TaskAuthorization taskAuthorization;
    HumanTaskEvents events;
    StreamBridge streamBridge;
    TaskTimeline timeline;
    TaskInbox inbox;
    ClaimTaskUseCase claim;
    ReleaseTaskUseCase release;
    ReassignTaskUseCase reassign;
    EscalateTaskUseCase escalate;
    CompleteTaskUseCase complete;

    @BeforeEach
    void setUp() {
        meanwhile = null;
        repository = new InMemoryFormExecutionRepository() {
            @Override
            public Optional<FormExecution> findById(String id) {
                var read = super.findById(id);
                happenMeanwhile();
                return read;
            }

            @Override
            public List<FormExecution> findByStepExecutionId(String stepExecutionId) {
                var read = super.findByStepExecutionId(stepExecutionId);
                happenMeanwhile();
                return read;
            }
        };
        formRepository = mock(FormRepository.class);
        when(formRepository.findById("approve")).thenReturn(Optional.of(new Form("approve", "Approve", "",
                List.of(new Field("decision", "Decision", FieldDataType.string, FieldStereotype.regular, false, "")))));
        taskAuthorization = mock(TaskAuthorization.class);
        events = mock(HumanTaskEvents.class);
        streamBridge = mock(StreamBridge.class);
        when(streamBridge.send(anyString(), any())).thenReturn(true);
        timeline = new TaskTimeline(streamBridge);
        inbox = new TaskInbox(repository, formRepository, taskAuthorization);
        claim = new ClaimTaskUseCase(repository, formRepository, inbox, taskAuthorization, events, timeline);
        release = new ReleaseTaskUseCase(repository, inbox, events, timeline);
        reassign = new ReassignTaskUseCase(repository, inbox, events, timeline);
        escalate = new EscalateTaskUseCase(repository, events);
        complete = new CompleteTaskUseCase(repository, formRepository, streamBridge, mock(FormsMetrics.class),
                taskAuthorization, events, inbox);
    }

    private List<io.mateu.workflow.dtos.events.integration.TaskStatusChanged> repliesSent() {
        return org.mockito.Mockito.mockingDetails(streamBridge).getInvocations().stream()
                .filter(call -> "send".equals(call.getMethod().getName()))
                .map(call -> call.getArguments()[1])
                .filter(io.mateu.workflow.dtos.events.integration.TaskStatusChanged.class::isInstance)
                .map(io.mateu.workflow.dtos.events.integration.TaskStatusChanged.class::cast).toList();
    }

    private static CompleteTaskCommand answering(String taskId, String decision) {
        return new CompleteTaskCommand(taskId, List.of(new io.mateu.workflow.domain.Value("decision", decision)));
    }

    /**
     * The same person's form sent twice at once with different answers (two tabs, a double click). Whichever comes
     * first, the engine is told one thing and the task's record says the same; the other is told theirs was not taken.
     */
    @org.junit.jupiter.api.Test
    void twoSubmissionsAtOnceLeaveTheRecordAndTheProcessWithTheSameAnswers() {
        save(task("t1").status(FormExecutionStatus.ASSIGNED).userId("carol"));
        // The second arrives while the first is telling the engine.
        var second = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var once = new java.util.concurrent.atomic.AtomicBoolean();
        when(streamBridge.send(anyString(), org.mockito.ArgumentMatchers.isA(
                io.mateu.workflow.dtos.events.integration.TaskStatusChanged.class))).thenAnswer(call -> {
            if (once.compareAndSet(false, true)) {
                second.set(org.assertj.core.api.Assertions.catchThrowable(() -> complete.handle(answering("t1", "REJECT"), CAROL)));
            }
            return true;
        });

        complete.handle(answering("t1", "APPROVE"), CAROL);

        assertThat(second.get()).isInstanceOf(TaskActionRefusedException.class).hasMessageContaining("already been submitted");
        assertThat(repliesSent()).isNotEmpty().allSatisfy(reply -> assertThat(reply.variables())
                .extracting(io.mateu.workflow.dtos.Variable::value).containsExactly("APPROVE"));
        assertThat(repository.findById("t1").orElseThrow().values())
                .containsExactly(new io.mateu.workflow.domain.Value("decision", "APPROVE"));
        assertThat(repository.findById("t1").orElseThrow().status()).isEqualTo(FormExecutionStatus.COMPLETED);
    }

    /**
     * A node that stops after telling the engine and before closing the task leaves it open with its answers on it.
     * Submitting it again closes it with those, which are the ones the process has.
     */
    @org.junit.jupiter.api.Test
    void aTaskLeftOpenAfterItsAnswerWasSentIsClosedWithThatAnswer() {
        save(task("t1").status(FormExecutionStatus.ASSIGNED).userId("carol"));
        when(streamBridge.send(anyString(), org.mockito.ArgumentMatchers.isA(
                io.mateu.workflow.dtos.events.integration.TaskStatusChanged.class))).thenAnswer(call -> {
            throw new StackOverflowError("the node stops here"); // nothing after this line runs
        }).thenReturn(true);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> complete.handle(answering("t1", "APPROVE"), CAROL))
                .isInstanceOf(StackOverflowError.class);
        assertThat(repository.findById("t1").orElseThrow().isOpen()).isTrue();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> complete.handle(answering("t1", "REJECT"), CAROL))
                .isInstanceOf(TaskActionRefusedException.class);

        assertThat(repliesSent()).hasSize(2).allSatisfy(reply -> assertThat(reply.variables())
                .extracting(io.mateu.workflow.dtos.Variable::value).containsExactly("APPROVE"));
        var closed = repository.findById("t1").orElseThrow();
        assertThat(closed.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(closed.values()).containsExactly(new io.mateu.workflow.domain.Value("decision", "APPROVE"));
    }

    /** A refused reply takes back what it wrote, and only that: a draft that was there is there again. */
    @org.junit.jupiter.api.Test
    void aRefusedReplyLeavesTheDraftAndAnEarlierSubmissionAsTheyWere() {
        var refusing = org.mockito.Mockito.when(streamBridge.send(anyString(), org.mockito.ArgumentMatchers.isA(
                io.mateu.workflow.dtos.events.integration.TaskStatusChanged.class)));
        refusing.thenReturn(false);
        var draft = List.of(new io.mateu.workflow.domain.Value("decision", "DRAFT"));
        save(task("t1").status(FormExecutionStatus.ASSIGNED).userId("carol").values(draft));
        save(task("t2").status(FormExecutionStatus.ASSIGNED).userId("carol").values(draft)
                .submittedAt(java.time.LocalDateTime.of(2026, 1, 1, 0, 0)));

        for (var id : List.of("t1", "t2")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> complete.handle(answering(id, "APPROVE"), CAROL))
                    .isInstanceOf(io.mateu.workflow.worker.WorkerReply.ReplyNotAcceptedException.class);
            assertThat(repository.findById(id).orElseThrow().values()).as(id).isEqualTo(draft);
        }
        assertThat(repository.findById("t1").orElseThrow().submittedAt()).isNull();
        // That one may have reached the engine: it is still the one that counts.
        assertThat(repository.findById("t2").orElseThrow().submittedAt()).isNotNull();
    }

    /** A reply the broker refused was not an answer: the person may give another. */
    @org.junit.jupiter.api.Test
    void afterARefusedReplyTheTaskTakesAnotherAnswer() {
        save(task("t1").status(FormExecutionStatus.ASSIGNED).userId("carol"));
        when(streamBridge.send(anyString(), org.mockito.ArgumentMatchers.isA(
                io.mateu.workflow.dtos.events.integration.TaskStatusChanged.class))).thenReturn(false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> complete.handle(answering("t1", "APPROVE"), CAROL))
                .isInstanceOf(io.mateu.workflow.worker.WorkerReply.ReplyNotAcceptedException.class);
        assertThat(repository.findById("t1").orElseThrow().values()).isEmpty();
        when(streamBridge.send(anyString(), any())).thenReturn(true);

        complete.handle(answering("t1", "REJECT"), CAROL);

        assertThat(repository.findById("t1").orElseThrow().values())
                .containsExactly(new io.mateu.workflow.domain.Value("decision", "REJECT"));
    }

    /**
     * What another writer does right after the next read of a task, once: the interleaving of two
     * transitions of one task — the first has read it, the second runs whole, the first writes.
     */
    Runnable meanwhile;

    private void happenMeanwhile() {
        var then = meanwhile;
        meanwhile = null;
        if (then != null) {
            then.run();
        }
    }

    private FormExecution save(FormExecution.FormExecutionBuilder task) {
        var built = task.build();
        repository.save(built);
        return built;
    }

    private static FormExecution.FormExecutionBuilder task(String id) {
        return FormExecution.builder().id(id).formId("approve").processId("p-1").stepId("approve")
                .stepExecutionId("se-" + id).status(FormExecutionStatus.PENDING)
                .variables(List.of()).values(List.of());
    }

    private FormExecution stored(String id) {
        return repository.findById(id).orElseThrow();
    }

    // ------------------------------------------------------------------ claim

    @Test
    void aCandidateClaimsATaskOfferedToTheirGroup() {
        save(task("t1").candidateGroups(List.of("finance")).restricted(true));

        var claimed = claim.handle("t1", CAROL);

        assertThat(claimed.userId()).isEqualTo("carol");
        assertThat(claimed.status()).isEqualTo(FormExecutionStatus.ASSIGNED);
        verify(events).changed(claimed, HumanTaskChanged.CLAIMED);
        verify(streamBridge).send(eq("upstream"), eq(new TaskLogEmitted("se-t1", MessageType.Info,
                "form approve claimed by carol")));
    }

    @Test
    void aTaskNotOfferedToTheCallerIsNotFoundForThem() {
        save(task("t1").candidateGroups(List.of("finance")).restricted(true));

        assertThatThrownBy(() -> claim.handle("t1", MALLORY)).isInstanceOf(TaskNotFoundException.class);
        assertThatThrownBy(() -> claim.handle("missing", CAROL)).isInstanceOf(TaskNotFoundException.class);
        assertThat(stored("t1").isAssigned()).isFalse();
    }

    @Test
    void claimingDoesNotTakeWorkAwayFromAPerson() {
        save(task("t1").userId("alice").status(FormExecutionStatus.ASSIGNED));

        // Somebody else holds it: an admin may see it but not take it.
        assertThatThrownBy(() -> claim.handle("t1", ADMIN)).isInstanceOf(TaskActionRefusedException.class)
                .hasMessageContaining("alice holds it");
        // Its holder claiming again is a no-op.
        assertThat(claim.handle("t1", ALICE).userId()).isEqualTo("alice");
        verify(events, never()).changed(any(), eq(HumanTaskChanged.CLAIMED));
    }

    @Test
    void aClosedTaskCannotBeClaimed() {
        save(task("t1").status(FormExecutionStatus.COMPLETED));

        assertThatThrownBy(() -> claim.handle("t1", ADMIN)).isInstanceOf(TaskActionRefusedException.class)
                .hasMessageContaining("COMPLETED");
    }

    @Test
    void theFormsRequirementsStillApply() {
        save(task("t1"));
        doThrow(new FlowAuthorizationDeniedException("no")).when(taskAuthorization)
                .refuseIfCallerMayNot(eq("claim"), any(), eq("t1"));

        assertThatThrownBy(() -> claim.handle("t1", ADMIN)).isInstanceOf(FlowAuthorizationDeniedException.class);
    }

    @Test
    void aTaskOnAFormTheCallerMayNotWorkOnIsNotFoundForThem() {
        save(task("t1"));
        when(taskAuthorization.enabled()).thenReturn(true);
        when(taskAuthorization.permittedFormIds()).thenReturn(Set.of("refund"));

        assertThatThrownBy(() -> inbox.get("t1", ADMIN)).isInstanceOf(TaskNotFoundException.class);
        assertThat(inbox.search(TaskQuery.open(), ADMIN).items()).isEmpty();
        assertThat(inbox.count(TaskQuery.open(), ADMIN)).isZero();
    }

    // ------------------------------------------------------------------ release

    @Test
    void theHolderReleasesATaskBackToItsCandidates() {
        save(task("t1").userId("carol").status(FormExecutionStatus.ASSIGNED).candidateGroups(List.of("finance"))
                .restricted(true));

        var released = release.handle("t1", CAROL);

        assertThat(released.isAssigned()).isFalse();
        assertThat(released.status()).isEqualTo(FormExecutionStatus.PENDING);
        assertThat(released.candidateGroups()).containsExactly("finance");
        verify(events).changed(released, HumanTaskChanged.RELEASED);
    }

    @Test
    void onlyTheHolderOrAnAdminReleases() {
        save(task("t1").userId("carol").status(FormExecutionStatus.ASSIGNED));

        assertThatThrownBy(() -> release.handle("t1", ALICE)).isInstanceOf(TaskNotFoundException.class);
        assertThat(release.handle("t1", ADMIN).isAssigned()).isFalse();
        assertThatThrownBy(() -> release.handle("t1", ADMIN)).isInstanceOf(TaskActionRefusedException.class);
    }

    // ------------------------------------------------------------------ reassign

    @Test
    void anAdminDecidesWhoATaskIsFor() {
        save(task("t1"));

        var toBob = reassign.handle("t1", ADMIN, " bob ", List.of("carol", " ", "carol"), List.of("/finance"));

        assertThat(toBob.userId()).isEqualTo("bob");
        assertThat(toBob.status()).isEqualTo(FormExecutionStatus.ASSIGNED);
        assertThat(toBob.candidateUsers()).containsExactly("carol");
        assertThat(toBob.candidateGroups()).containsExactly("finance");
        assertThat(toBob.isRestricted()).isTrue();
        verify(events).changed(toBob, HumanTaskChanged.ASSIGNED);

        var toEverybody = reassign.handle("t1", ADMIN, null, null, null);
        assertThat(toEverybody.isAssigned()).isFalse();
        assertThat(toEverybody.status()).isEqualTo(FormExecutionStatus.PENDING);
        assertThat(toEverybody.isRestricted()).isFalse();
    }

    @Test
    void onlyAnAdminReassigns() {
        save(task("t1"));

        assertThatThrownBy(() -> reassign.handle("t1", ALICE, "alice", null, null))
                .isInstanceOf(TaskActionRefusedException.class)
                .matches(e -> ((TaskActionRefusedException) e).forbidden());
        save(task("t2").status(FormExecutionStatus.COMPLETED));
        assertThatThrownBy(() -> reassign.handle("t2", ADMIN, "alice", null, null))
                .isInstanceOf(TaskActionRefusedException.class)
                .matches(e -> !((TaskActionRefusedException) e).forbidden());
    }

    // ------------------------------------------------------------------ escalate

    @Test
    void aReassigningEscalationGivesTheTaskToWhoeverItNamesNowOnce() {
        save(task("t1").userId("alice").status(FormExecutionStatus.ASSIGNED).restricted(true));
        var to = new HumanTaskAssignment(null, List.of(), List.of("/managers"), null, null, null, null);
        var escalation = new HumanTaskEscalationRequested("se-t1", "p-1", "approve", 1, "reassign", to, null,
                "2026-10-19T10:00:00Z");

        escalate.handle(escalation);

        var escalated = stored("t1");
        assertThat(escalated.isAssigned()).isFalse();
        assertThat(escalated.status()).isEqualTo(FormExecutionStatus.PENDING);
        assertThat(escalated.candidateGroups()).containsExactly("managers");
        assertThat(escalated.escalations()).isEqualTo(1);
        assertThat(escalated.escalatedAt()).isNotNull();
        verify(events).changed(escalated, HumanTaskChanged.ESCALATED);
        verify(events, never()).changed(any(), eq(HumanTaskChanged.ASSIGNED));

        // Redelivered: already at that level, nothing changes.
        escalate.handle(escalation);
        assertThat(stored("t1")).isEqualTo(escalated);
    }

    @Test
    void anEscalationToAPersonAssignsTheTaskToThem() {
        save(task("t1").candidateGroups(List.of("finance")).restricted(true));

        escalate.handle(new HumanTaskEscalationRequested("se-t1", "p-1", "approve", 2, "reassign",
                new HumanTaskAssignment("boss", List.of(), List.of(), null, null, null, null), null, "now"));

        var escalated = stored("t1");
        assertThat(escalated.userId()).isEqualTo("boss");
        assertThat(escalated.status()).isEqualTo(FormExecutionStatus.ASSIGNED);
        assertThat(escalated.candidateGroups()).isEmpty();
        assertThat(escalated.escalations()).isEqualTo(2);
        verify(events).changed(escalated, HumanTaskChanged.ASSIGNED);
    }

    @Test
    void aNotifyingEscalationIsRecordedAndAnnouncedAndAClosedTaskIsNeverReopened() {
        save(task("t1"));
        save(task("t2").stepExecutionId("se-t1").status(FormExecutionStatus.COMPLETED).userId("alice"));

        escalate.handle(new HumanTaskEscalationRequested("se-t1", "p-1", "approve", 1, "notify", null, null, "now"));
        escalate.handle(new HumanTaskEscalationRequested("se-t1", "p-1", "approve", 2, "reassign",
                new HumanTaskAssignment("boss", List.of(), List.of(), null, null, null, null), null, "now"));

        assertThat(stored("t1").escalations()).isEqualTo(2);
        assertThat(stored("t1").userId()).isEqualTo("boss");
        assertThat(stored("t2").status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(stored("t2").userId()).isEqualTo("alice");
        assertThat(stored("t2").escalations()).isEqualTo(2);
    }

    // ------------------------------------------------------------------ complete

    @Test
    void onlyTheHolderCompletesForAPerson() {
        save(task("t1").userId("alice").status(FormExecutionStatus.ASSIGNED).restricted(true));

        assertThatThrownBy(() -> complete.handle(new CompleteTaskCommand("t1", List.of()), ADMIN))
                .isInstanceOf(TaskActionRefusedException.class).hasMessageContaining("(alice)");
        save(task("t2"));
        assertThatThrownBy(() -> complete.handle(new CompleteTaskCommand("t2", List.of()), ALICE))
                .isInstanceOf(TaskActionRefusedException.class).hasMessageContaining("claim it first");

        complete.handle(new CompleteTaskCommand("t1", List.of(new Value("decision", "OK"))), ALICE);

        var done = stored("t1");
        assertThat(done.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(done.values()).containsExactly(new Value("decision", "OK"));
        verify(events).changed(done, HumanTaskChanged.COMPLETED);
    }

    // ------------------------------------------------------------------ two transitions at once

    /**
     * An escalation that reassigns, applied while the holder completes the task: the task stays completed,
     * with its answers and its holder — it used to go back to PENDING for the new candidates, answers gone,
     * although the engine had been told it was done.
     */
    @Test
    void anEscalationArrivingWhileTheTaskIsCompletedDoesNotReopenIt() {
        save(task("t1").userId("alice").status(FormExecutionStatus.ASSIGNED));
        meanwhile = () -> complete.handle(new CompleteTaskCommand("t1", List.of(new Value("decision", "OK"))), ALICE);

        escalate.handle(new HumanTaskEscalationRequested("se-t1", "p-1", "approve", 1, "reassign",
                new HumanTaskAssignment(null, List.of(), List.of("managers"), null, null, null, null), null,
                "2026-10-19T10:00:00Z"));

        var task = stored("t1");
        assertThat(task.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(task.userId()).isEqualTo("alice");
        assertThat(task.values()).containsExactly(new Value("decision", "OK"));
        assertThat(task.candidateGroups()).isEmpty();
        assertThat(task.escalations()).as("recorded, as on any closed task").isEqualTo(1);
    }

    /** The other way round: the completion keeps the escalation that was recorded while it was being submitted. */
    @Test
    void aCompletionKeepsTheEscalationRecordedWhileItWasSubmitted() {
        save(task("t1").userId("alice").status(FormExecutionStatus.ASSIGNED));
        meanwhile = () -> escalate.handle(new HumanTaskEscalationRequested("se-t1", "p-1", "approve", 1, "notify",
                null, null, "2026-10-19T10:00:00Z"));

        complete.handle(new CompleteTaskCommand("t1", List.of(new Value("decision", "OK"))), ALICE);

        var task = stored("t1");
        assertThat(task.status()).isEqualTo(FormExecutionStatus.COMPLETED);
        assertThat(task.escalations()).isEqualTo(1);
    }

    /** A release, a reassignment or a cancellation that read the task open and writes after its completion changes nothing. */
    @Test
    void aTaskCompletedMeanwhileIsNotReleasedReassignedOrCancelled() {
        var metrics = mock(FormsMetrics.class);
        var cancel = new io.mateu.workflow.application.usecases.canceltask.CancelTaskUseCase(repository, metrics, events);
        for (var id : List.of("t1", "t2", "t3")) {
            save(task(id).userId("alice").status(FormExecutionStatus.ASSIGNED));
        }

        meanwhile = () -> complete.handle(new CompleteTaskCommand("t1", List.of(new Value("decision", "OK"))), ALICE);
        assertThatThrownBy(() -> release.handle("t1", ALICE)).isInstanceOf(TaskActionRefusedException.class);
        meanwhile = () -> complete.handle(new CompleteTaskCommand("t2", List.of(new Value("decision", "OK"))), ALICE);
        assertThatThrownBy(() -> reassign.handle("t2", ADMIN, "bob", List.of(), List.of()))
                .isInstanceOf(TaskActionRefusedException.class);
        meanwhile = () -> complete.handle(new CompleteTaskCommand("t3", List.of(new Value("decision", "OK"))), ALICE);
        cancel.handle(new io.mateu.workflow.application.usecases.canceltask.CancelTaskCommand("se-t3"));

        for (var id : List.of("t1", "t2", "t3")) {
            var task = stored(id);
            assertThat(task.status()).as(id).isEqualTo(FormExecutionStatus.COMPLETED);
            assertThat(task.userId()).as(id).isEqualTo("alice");
            assertThat(task.values()).as(id).containsExactly(new Value("decision", "OK"));
        }
        verify(events, never()).changed(any(), eq(HumanTaskChanged.RELEASED));
        verify(events, never()).changed(any(), eq(HumanTaskChanged.ASSIGNED));
        verify(events, never()).changed(any(), eq(HumanTaskChanged.CANCELLED));
        org.mockito.Mockito.verifyNoInteractions(metrics);
    }

    /** And a cancellation that gets in first stays: the completion that read the task open does not write over it. */
    @Test
    void aTaskCancelledMeanwhileIsNotWrittenOverByItsCompletion() {
        var cancel = new io.mateu.workflow.application.usecases.canceltask.CancelTaskUseCase(repository,
                mock(FormsMetrics.class), events);
        save(task("t1").userId("alice").status(FormExecutionStatus.ASSIGNED));
        // complete reads the task twice (the inbox, then nothing else): the cancellation lands after the read.
        meanwhile = () -> cancel.handle(new io.mateu.workflow.application.usecases.canceltask.CancelTaskCommand("se-t1"));

        complete.handle(new CompleteTaskCommand("t1", List.of(new Value("decision", "OK"))), ALICE);

        assertThat(stored("t1").status()).isEqualTo(FormExecutionStatus.CANCELLED);
        assertThat(stored("t1").values()).isEmpty();
        verify(events, never()).changed(any(), eq(HumanTaskChanged.COMPLETED));
    }

    // ------------------------------------------------------------------ timeline

    @Test
    void aTimelineLineThatCannotBeWrittenNeverFailsTheAction() {
        when(streamBridge.send(eq("upstream"), any())).thenThrow(new IllegalStateException("broker down"));

        assertThatCode(() -> timeline.log("se-1", "claimed")).doesNotThrowAnyException();
        assertThatCode(() -> timeline.log(null, "claimed")).doesNotThrowAnyException();
    }
}
