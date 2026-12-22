package io.mateu.workflow.domain.services;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.services.CompensationService.Outcome;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CompensationServiceTest {

    private final CompensationService service = new CompensationService();
    private final LocalDateTime t0 = LocalDateTime.of(2026, 1, 1, 0, 0);

    private Step step(String id, boolean compensable, String compensationStepId) {
        return new Step(id, "wd", StepType.ACTION, id, null, null, null, null, false, "topic",
                null, null, null, null, 0, null, null, null, null, 0, 0, compensable, compensationStepId, 0, null);
    }

    private StepExecution exec(String stepId, StepExecutionStatus status, boolean compensable,
                               String compensationStepId, long order, LocalDateTime finishedAt) {
        return StepExecution.builder()
                .id("se-" + stepId).processId("p").workflowDefinitionId("wd").stepId(stepId)
                .stepJson(JsonSerializer.toJson(step(stepId, compensable, compensationStepId)))
                .status(status).order(order).finishedAt(finishedAt)
                .variables(List.of()).build();
    }

    private StepExecution comp(String stepId, StepExecutionStatus status) {
        return exec(stepId, status, false, null, 0, null);
    }

    @Test
    void theOldRollbackableFieldNameStillDeserialisesAsCompensable() {
        // Definitions and in-flight step JSON written before the rename carry `rollbackable`; the
        // @JsonAlias must keep them meaning `compensable`, or an upgrade would silently stop
        // compensating every process already running. Read through the same serializer the engine
        // uses at runtime.
        var step = JsonSerializer.pojoFromJson(
                "{\"id\":\"a\",\"rollbackable\":true,\"compensationStepId\":\"ca\"}", Step.class);
        assertThat(step.compensable()).isTrue();
        assertThat(step.compensationStepId()).isEqualTo("ca");
    }

    @Test
    void aTimeoutRoutedToItsOnTimeoutStepDoesNotRollBack() {
        // review timed out and routes to ship: the flow carries on, so nothing is compensated —
        // compensating here as well is what let a process both roll back and run to its END.
        var routed = "{\"id\":\"review\",\"type\":\"USER_TASK\",\"timeout\":600000,\"onTimeoutStepId\":\"ship\"}";
        var review = StepExecution.builder()
                .id("se-review").processId("p").workflowDefinitionId("wd").stepId("review")
                .stepJson(routed)
                .status(StepExecutionStatus.TIMEOUT).order(2).finishedAt(t0.plusSeconds(2))
                .variables(List.of()).build();
        var decision = service.decide(List.of(
                exec("charge", StepExecutionStatus.COMPLETED, true, "refund", 1, t0.plusSeconds(1)),
                review,
                comp("refund", StepExecutionStatus.CREATED)));

        assertThat(decision.outcome()).isEqualTo(Outcome.NONE);
    }

    @Test
    void aCompensationSeveralStepsNameRunsOncePerStepItUndoes() {
        // flight and hotel both name `cancel`: a single run of it would be taken as having undone both.
        var decision = service.decide(List.of(
                exec("flight", StepExecutionStatus.COMPLETED, true, "cancel", 1, t0.plusSeconds(1)),
                exec("hotel", StepExecutionStatus.COMPLETED, true, "cancel", 2, t0.plusSeconds(2)),
                exec("pay", StepExecutionStatus.ERROR, false, null, 3, t0.plusSeconds(3)),
                comp("cancel", StepExecutionStatus.CREATED)));

        assertThat(decision.outcome()).isEqualTo(Outcome.RUN);
        assertThat(decision.shared()).isTrue();
        assertThat(decision.isMultiUnit()).isTrue();
        assertThat(decision.units()).extracting(StepExecution::getStepId).containsExactly("hotel");
    }

    @Test
    void anUnroutedTimeoutStillRollsBack() {
        var decision = service.decide(List.of(
                exec("charge", StepExecutionStatus.COMPLETED, true, "refund", 1, t0.plusSeconds(1)),
                exec("ship", StepExecutionStatus.TIMEOUT, false, null, 2, t0.plusSeconds(2)),
                comp("refund", StepExecutionStatus.CREATED)));

        assertThat(decision.outcome()).isEqualTo(Outcome.RUN);
    }

    @Test
    void noneWhenNoStepFailed() {
        var decision = service.decide(List.of(
                exec("a", StepExecutionStatus.COMPLETED, true, "ca", 1, t0.plusSeconds(1)),
                comp("ca", StepExecutionStatus.CREATED)));

        assertThat(decision.outcome()).isEqualTo(Outcome.NONE);
    }

    @Test
    void noneWhenFailedButNothingCompensable() {
        var decision = service.decide(List.of(
                exec("a", StepExecutionStatus.COMPLETED, false, null, 1, t0.plusSeconds(1)),
                exec("b", StepExecutionStatus.ERROR, false, null, 2, t0.plusSeconds(2))));

        assertThat(decision.outcome()).isEqualTo(Outcome.NONE);
    }

    @Test
    void compensatesCompletedStepsButNotTheFailedOne() {
        // charge completed (compensation: refund); ship then failed (compensation: unship).
        // Only the completed step is compensated — the failed step committed nothing to undo, so
        // its own compensation must never run.
        var decision = service.decide(List.of(
                exec("charge", StepExecutionStatus.COMPLETED, true, "refund", 1, t0.plusSeconds(1)),
                exec("ship", StepExecutionStatus.ERROR, true, "unship", 2, t0.plusSeconds(2)),
                comp("refund", StepExecutionStatus.CREATED),
                comp("unship", StepExecutionStatus.CREATED)));

        assertThat(decision.outcome()).isEqualTo(Outcome.RUN);
        assertThat(decision.next().getStepId()).isEqualTo("refund");
    }

    @Test
    void aFailedStepAloneCompensatesNothing() {
        // The failure that triggers the rollback, with nothing completed before it: there is no
        // committed work to reverse, so this is a plain error, not a saga rollback.
        var decision = service.decide(List.of(
                exec("charge", StepExecutionStatus.ERROR, true, "refund", 1, t0.plusSeconds(1)),
                comp("refund", StepExecutionStatus.CREATED)));

        assertThat(decision.outcome()).isEqualTo(Outcome.NONE);
    }

    @Test
    void compensatesCompletedStepsInReverseExecutionOrder() {
        // a, b completed (compensable); c then failed. Only a and b are compensated — c is not —
        // and they are undone latest-completed first (b before a).
        var a = exec("a", StepExecutionStatus.COMPLETED, true, "ca", 1, t0.plusSeconds(1));
        var b = exec("b", StepExecutionStatus.COMPLETED, true, "cb", 2, t0.plusSeconds(2));
        var c = exec("c", StepExecutionStatus.ERROR, true, "cc", 3, t0.plusSeconds(3));

        // Round 1: latest-COMPLETED (b) is undone first — not c, which failed.
        var first = service.decide(List.of(a, b, c,
                comp("ca", StepExecutionStatus.CREATED),
                comp("cb", StepExecutionStatus.CREATED),
                comp("cc", StepExecutionStatus.CREATED)));
        assertThat(first.outcome()).isEqualTo(Outcome.RUN);
        assertThat(first.next().getStepId()).isEqualTo("cb");

        // Round 2: cb done → a's compensation is next.
        var second = service.decide(List.of(a, b, c,
                comp("ca", StepExecutionStatus.CREATED),
                comp("cb", StepExecutionStatus.COMPLETED),
                comp("cc", StepExecutionStatus.CREATED)));
        assertThat(second.next().getStepId()).isEqualTo("ca");

        // Round 3: cb, ca done → fully rolled back, without ever touching c's compensation (cc).
        var done = service.decide(List.of(a, b, c,
                comp("ca", StepExecutionStatus.COMPLETED),
                comp("cb", StepExecutionStatus.COMPLETED),
                comp("cc", StepExecutionStatus.CREATED)));
        assertThat(done.outcome()).isEqualTo(Outcome.DONE);
    }

    // The compensable work in these is a COMPLETED step "a" (compensation "ca"); "f" is the later
    // failure that triggers the rollback and is itself never compensated.
    @Test
    void waitsWhileACompensationIsInFlight() {
        var decision = service.decide(List.of(
                exec("a", StepExecutionStatus.COMPLETED, true, "ca", 1, t0.plusSeconds(1)),
                exec("f", StepExecutionStatus.ERROR, false, null, 2, t0.plusSeconds(2)),
                comp("ca", StepExecutionStatus.PENDING)));

        assertThat(decision.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(decision.next()).isNull();
    }

    @Test
    void haltsWhenACompensationItselfFailed() {
        var decision = service.decide(List.of(
                exec("a", StepExecutionStatus.COMPLETED, true, "ca", 1, t0.plusSeconds(1)),
                exec("f", StepExecutionStatus.ERROR, false, null, 2, t0.plusSeconds(2)),
                comp("ca", StepExecutionStatus.ERROR)));

        assertThat(decision.outcome()).isEqualTo(Outcome.FAILED);
    }

    @Test
    void waitsWhileACompensationIsAwaitingItsOwnRetry() {
        // A compensation with retries left, parked in AWAITING_RETRY, is still in flight — the
        // chain must wait for it, not treat it as failed or skip past it.
        var decision = service.decide(List.of(
                exec("a", StepExecutionStatus.COMPLETED, true, "ca", 1, t0.plusSeconds(1)),
                exec("f", StepExecutionStatus.ERROR, false, null, 2, t0.plusSeconds(2)),
                comp("ca", StepExecutionStatus.AWAITING_RETRY)));

        assertThat(decision.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(decision.next()).isNull();
    }

    @Test
    void eachCompletedPassOfALoopIsAUnitToUndoNewestFirst() {
        var first = exec("charge", StepExecutionStatus.COMPLETED, true, "refund", 1, t0.plusSeconds(1));
        first.supersede(StepExecution.LOOP_LOOPED);
        var second = exec("charge", StepExecutionStatus.COMPLETED, true, "refund", 1, t0.plusSeconds(3))
                .toBuilder().id("se-charge-2").iteration(1).build();
        var decision = service.decide(List.of(first, second,
                exec("ship", StepExecutionStatus.ERROR, false, null, 2, t0.plusSeconds(4)),
                comp("refund", StepExecutionStatus.CREATED)));

        assertThat(decision.outcome()).isEqualTo(Outcome.RUN);
        assertThat(decision.isMultiUnit()).isTrue();
        assertThat(decision.units()).extracting(StepExecution::getId).containsExactly("se-charge-2", "se-charge");
    }

    @Test
    void theCompletedIterationsOfAFailedForEachAreUndoneAndTheContainerIsNot() {
        var container = exec("reserve", StepExecutionStatus.ERROR, true, "release", 1, t0.plusSeconds(5))
                .toBuilder().scopeJson("{\"total\":2}").build();
        var done = exec("reserve", StepExecutionStatus.COMPLETED, true, "release", 1, t0.plusSeconds(2))
                .toBuilder().id("it-0").parentExecutionId("se-reserve").itemIndex(0).build();
        var failed = exec("reserve", StepExecutionStatus.ERROR, true, "release", 1, t0.plusSeconds(4))
                .toBuilder().id("it-1").parentExecutionId("se-reserve").itemIndex(1).build();
        var decision = service.decide(List.of(container, done, failed, comp("release", StepExecutionStatus.CREATED)));

        assertThat(decision.outcome()).isEqualTo(Outcome.RUN);
        assertThat(decision.isMultiUnit()).isTrue();
        assertThat(decision.units()).extracting(StepExecution::getId).containsExactly("it-0");
    }

    @Test
    void aCompensationRunningOverSeveralUnitsIsWaitedFor() {
        var compensation = comp("refund", StepExecutionStatus.PENDING).toBuilder().scopeJson("{\"total\":2,\"compensates\":\"charge\"}").build();
        var decision = service.decide(List.of(
                exec("charge", StepExecutionStatus.COMPLETED, true, "refund", 1, t0.plusSeconds(1)),
                exec("ship", StepExecutionStatus.ERROR, false, null, 2, t0.plusSeconds(2)),
                compensation));
        assertThat(decision.outcome()).isEqualTo(Outcome.WAITING);
        assertThat(compensation.compensatedStepId()).isEqualTo("charge");
    }

    // ------------------------------------------------- iterations that complete after being cancelled

    private StepExecution iteration(String id, int index, StepExecutionStatus status, LocalDateTime finishedAt) {
        return exec("reserve", status, true, "release", 1, finishedAt)
                .toBuilder().id(id).parentExecutionId("se-reserve").itemIndex(index).build();
    }

    private StepExecution failedForEach() {
        return exec("reserve", StepExecutionStatus.ERROR, true, "release", 1, t0.plusSeconds(5))
                .toBuilder().scopeJson("{\"total\":3}").build();
    }

    private StepExecution releaseRun(StepExecutionStatus status, String scopeJson, LocalDateTime startedAt) {
        return comp("release", status).toBuilder().scopeJson(scopeJson).startedAt(startedAt).build();
    }

    @Test
    void anIterationThatCompletedAfterItsStepWasUndoneIsUndoneByAnotherRun() {
        var decision = service.decide(List.of(failedForEach(),
                iteration("it-0", 0, StepExecutionStatus.COMPLETED, t0.plusSeconds(2)),
                iteration("it-1", 1, StepExecutionStatus.COMPLETED, t0.plusSeconds(9)),
                iteration("it-2", 2, StepExecutionStatus.ERROR, t0.plusSeconds(4)),
                releaseRun(StepExecutionStatus.COMPLETED,
                        "{\"total\":1,\"compensates\":\"reserve\",\"units\":\"it-0\"}", t0.plusSeconds(6))));

        assertThat(decision.outcome()).isEqualTo(Outcome.RUN_AGAIN);
        assertThat(decision.next().getStepId()).isEqualTo("release");
        assertThat(decision.units()).extracting(StepExecution::getId).containsExactly("it-1");
    }

    @Test
    void aRunThatRecordedItsUnitsCoversThemAll() {
        var decision = service.decide(List.of(failedForEach(),
                iteration("it-0", 0, StepExecutionStatus.COMPLETED, t0.plusSeconds(2)),
                iteration("it-1", 1, StepExecutionStatus.COMPLETED, t0.plusSeconds(3)),
                iteration("it-2", 2, StepExecutionStatus.ERROR, t0.plusSeconds(4)),
                releaseRun(StepExecutionStatus.COMPLETED,
                        "{\"total\":2,\"compensates\":\"reserve\",\"units\":\"it-1,it-0\"}", t0.plusSeconds(6))));

        assertThat(decision.outcome()).isEqualTo(Outcome.DONE);
    }

    @Test
    void aRunThatDidNotRecordItsUnitsCoversWhatHadCompletedWhenItStarted() {
        var legacy = "{\"total\":1,\"compensates\":\"reserve\"}";
        var before = service.decide(List.of(failedForEach(),
                iteration("it-0", 0, StepExecutionStatus.COMPLETED, t0.plusSeconds(2)),
                iteration("it-2", 2, StepExecutionStatus.ERROR, t0.plusSeconds(4)),
                releaseRun(StepExecutionStatus.COMPLETED, legacy, t0.plusSeconds(6))));
        assertThat(before.outcome()).isEqualTo(Outcome.DONE);

        var after = service.decide(List.of(failedForEach(),
                iteration("it-0", 0, StepExecutionStatus.COMPLETED, t0.plusSeconds(2)),
                iteration("it-1", 1, StepExecutionStatus.COMPLETED, t0.plusSeconds(9)),
                iteration("it-2", 2, StepExecutionStatus.ERROR, t0.plusSeconds(4)),
                releaseRun(StepExecutionStatus.COMPLETED, legacy, t0.plusSeconds(6))));
        assertThat(after.outcome()).isEqualTo(Outcome.RUN_AGAIN);
        assertThat(after.units()).extracting(StepExecution::getId).containsExactly("it-1");
    }

    @Test
    void aCompensationCancelledBeforeItEverRanIsRevivedByALateIteration() {
        var decision = service.decide(List.of(failedForEach(),
                iteration("it-1", 1, StepExecutionStatus.COMPLETED, t0.plusSeconds(9)),
                iteration("it-2", 2, StepExecutionStatus.ERROR, t0.plusSeconds(4)),
                releaseRun(StepExecutionStatus.CANCELLED, null, null)));

        assertThat(decision.outcome()).isEqualTo(Outcome.RUN_AGAIN);
        assertThat(decision.units()).extracting(StepExecution::getId).containsExactly("it-1");
    }

    @Test
    void aCompensationCancelledAfterItStartedStillHaltsTheRollback() {
        var decision = service.decide(List.of(failedForEach(),
                iteration("it-1", 1, StepExecutionStatus.COMPLETED, t0.plusSeconds(9)),
                iteration("it-2", 2, StepExecutionStatus.ERROR, t0.plusSeconds(4)),
                releaseRun(StepExecutionStatus.CANCELLED, "{\"total\":1,\"compensates\":\"reserve\"}", t0.plusSeconds(6))));

        assertThat(decision.outcome()).isEqualTo(Outcome.FAILED);
    }

    @Test
    void aRunAgainWaitsWhileAnotherCompensationIsInFlight() {
        var charge = exec("charge", StepExecutionStatus.COMPLETED, true, "refund", 0, t0.plusSeconds(1));
        var decision = service.decide(List.of(failedForEach(), charge,
                iteration("it-1", 1, StepExecutionStatus.COMPLETED, t0.plusSeconds(9)),
                iteration("it-2", 2, StepExecutionStatus.ERROR, t0.plusSeconds(4)),
                releaseRun(StepExecutionStatus.COMPLETED, "{\"total\":1,\"compensates\":\"reserve\",\"units\":\"it-0\"}", t0.plusSeconds(6)),
                comp("refund", StepExecutionStatus.PENDING)));

        assertThat(decision.outcome()).isEqualTo(Outcome.WAITING);
    }
}
