package io.mateu.workflow.test;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Scopes: a PROCESS step's child is a group of steps that timer, message, event and error boundaries act
 * on — cut it short, run a side path beside it, catch its failure, roll back only it.
 */
@EventConductorTest
class ScopeBoundariesTest {

    // ------------------------------------------------------------------------------- timers

    @Test
    void anInterruptingTimerCutsTheScopeShortRollsItBackAndGoesOnAtItsHandler(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("liberar-hab").thenComplete();
        runtime.whenTask("avisar-retraso").thenComplete();
        runtime.whenTask("recordar-proveedor").thenComplete();
        // The supplier never answers: confirmar-proveedor is not stubbed, so it waits.

        var booking = runtime.start("scope-timer", "scope-timer-1", Map.of());
        assertThat(booking).isRunning();

        // The reminder fires every 30 minutes while the scope runs: at 0:30, 1:00 and 1:30.
        runtime.advanceTime(Duration.ofMinutes(110));
        assertThat(booking).isRunning().hasFiredBoundary("reservar", "recordatorio", 3);
        runtime.advanceTime(Duration.ofMinutes(10));

        assertThat(booking).isCompleted()
                .hasInterruptedScope("reservar", "plazo")
                .hasPassedSteps("avisar-retraso")
                .hasNotPassedSteps("confirmada", "end")
                .hasCompensatedScope("reservar")
                // At 2:00 the reminder is due too; whichever goes first, it fires no more once the deadline has.
                .hasFiredBoundary("reservar", "plazo", 1);
        assertThat(runtime.invocationsOf("liberar")).hasSize(1);
        assertThat(runtime.invocationsOf("recordar").size()).isBetween(3, 4);
        runtime.advanceTime(Duration.ofHours(1));
        assertThat(runtime.invocationsOf("recordar").size()).isBetween(3, 4);
        assertThat(booking).stepExecutions("reservar").first()
                .extracting(e -> e.getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
    }

    @Test
    void aScopeThatFinishesInTimeDisarmsItsTimers(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("confirmar-huesped").thenComplete();
        runtime.whenTask("recordar-proveedor").thenComplete();

        var booking = runtime.start("scope-timer", "scope-timer-2", Map.of());
        runtime.advanceTime(Duration.ofMinutes(45));
        var child = runtime.childrenOf(booking, "reservar").getFirst();
        runtime.completeTask(child, "confirmar");

        assertThat(booking).isCompleted()
                .hasNotInterruptedScope("reservar")
                .hasPassedSteps("confirmada", "end")
                .hasFiredBoundary("reservar", "recordatorio", 1)
                .hasNoCompensations();
        assertThat(child.status()).isEqualTo(ProcessStatus.COMPLETED);
        // Nothing is left armed: the deadline that would have gone off at 2:00 does nothing.
        runtime.advanceTime(Duration.ofHours(3));
        assertThat(runtime.invocationsOf("avisar-retraso")).isEmpty();
        assertThat(booking.stepExecutions("reservar~plazo")).extracting(e -> e.getStatus())
                .containsOnly(StepExecutionStatus.CANCELLED);
    }

    @Test
    void anInterruptingTimerWithoutCompensateOnlyCancelsTheScope(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("liberar-hab").thenComplete();
        runtime.whenTask("avisar-retraso").thenComplete();

        var booking = runtime.start("scope-timer-cancel", "scope-timer-3", Map.of());
        runtime.advanceTime(Duration.ofHours(2));

        assertThat(booking).isCompleted().hasInterruptedScope("reservar", "boundary-1").hasPassedSteps("avisar-retraso");
        assertThat(runtime.childrenOf(booking, "reservar")).extracting(TestProcess::status)
                .containsExactly(ProcessStatus.CANCELLED);
        assertThat(runtime.invocationsOf("liberar")).isEmpty();
    }

    @Test
    void aLateCompletionAfterTheInterruptChangesNothing(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("avisar-retraso").thenComplete();

        var booking = runtime.start("scope-timer-cancel", "scope-timer-4", Map.of());
        var child = runtime.childrenOf(booking, "reservar").getFirst();
        runtime.advanceTime(Duration.ofHours(2));
        assertThat(booking).isCompleted();

        // The supplier answers after the deadline: its worker's report reaches a cancelled step.
        try {
            runtime.completeTask(child, "confirmar");
        } catch (AssertionError ignored) {
            // The task is no longer parked: the cancel already took it away. Either way nothing moves.
        }

        assertThat(booking).isCompleted().hasNotPassedSteps("end");
        assertThat(child.status()).isEqualTo(ProcessStatus.CANCELLED);
    }

    // ------------------------------------------------------------------------------- messages and events

    @Test
    void aMessageCallsTheScopeOffFromOutside(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("liberar-hab").thenComplete();
        runtime.whenTask("confirmar-anulacion").thenComplete();

        var booking = runtime.start("scope-message", "scope-msg-1", Map.of("bookingId", "B-1"));
        runtime.sendMessage("anular-reserva", "scope-msg-1");

        assertThat(booking).isCompleted()
                .hasInterruptedScope("reservar", "anulada")
                .hasCompensatedScope("reservar")
                .hasPassedSteps("anular")
                .hasNotPassedSteps("alternativas", "end");
    }

    @Test
    void aDomainEventCallsTheScopeOff(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("liberar-hab").thenComplete();
        runtime.whenTask("ofrecer-alternativas").thenComplete();

        var booking = runtime.start("scope-message", "scope-event-1", Map.of("bookingId", "B-7"));
        runtime.publishEvent("hotel-events", "room.closed", Map.of("bookingId", "B-7"));

        assertThat(booking).isCompleted()
                .hasInterruptedScope("reservar", "cierre")
                .hasPassedSteps("alternativas")
                .hasNotPassedSteps("anular");
    }

    @Test
    void aNonInterruptingMessageRunsASidePathAndTheScopeGoesOn(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("avisar-recepcion").thenComplete();

        var booking = runtime.start("scope-message", "scope-note-1", Map.of("bookingId", "B-2"));
        runtime.sendMessage("nota-recepcion", "scope-note-1");

        assertThat(booking).isRunning().hasFiredBoundary("reservar", "nota", 1).hasPassedSteps("avisar-recepcion")
                .hasNotInterruptedScope("reservar");

        runtime.completeTask(runtime.childrenOf(booking, "reservar").getFirst(), "confirmar");
        assertThat(booking).isCompleted().hasPassedSteps("end");
    }

    @Test
    void aMessageAfterTheScopeFinishedIsIgnored(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("confirmar-proveedor").thenComplete();

        var booking = runtime.start("scope-message", "scope-msg-late", Map.of("bookingId", "B-3"));
        assertThat(booking).isCompleted().hasPassedSteps("end");

        runtime.sendMessage("anular-reserva", "scope-msg-late");

        assertThat(booking).isCompleted().hasNotInterruptedScope("reservar").hasNotPassedSteps("anular");
    }

    // ------------------------------------------------------------------------------- errors

    @Test
    void anErrorBoundaryCatchesABusinessErrorAndTheProcessGoesOn(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("liberar-hab").thenComplete();
        runtime.whenTask("confirmar-proveedor").thenFail("SIN_DISPONIBILIDAD", false);
        runtime.whenTask("ofrecer-alternativas").thenComplete();

        var booking = runtime.start("scope-error", "scope-error-1", Map.of());

        assertThat(booking).isCompleted()
                .hasCaughtScopeError("reservar", "sin-disponibilidad")
                .hasPassedSteps("alternativas")
                .hasNotPassedSteps("confirmada", "end");
        // The scope's own saga undid what it had done; nothing outside it was compensated.
        assertThat(runtime.childrenOf(booking, "reservar")).extracting(TestProcess::status)
                .containsExactly(ProcessStatus.COMPENSATED);
        assertThat(runtime.invocationsOf("liberar")).hasSize(1);
        assertThat(booking).hasNoCompensations();
    }

    @Test
    void anHttpErrorCodeIsCaughtByName(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenFail("HTTP_409", false);
        runtime.whenTask("ofrecer-alternativas").thenComplete();

        var booking = runtime.start("scope-error", "scope-error-2", Map.of());

        assertThat(booking).isCompleted().hasCaughtScopeError("reservar", "sin-disponibilidad");
    }

    @Test
    void anErrorTheBoundaryDoesNotCatchFailsTheProcess(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("liberar-hab").thenComplete();
        runtime.whenTask("confirmar-proveedor").thenFail("PROVEEDOR_CAIDO", false);

        var booking = runtime.start("scope-error", "scope-error-3", Map.of());

        assertThat(booking).isFailed().hasNotPassedSteps("alternativas");
        assertThat(booking).stepExecutions("reservar").first()
                .extracting(e -> e.getFailureCode()).isEqualTo("PROVEEDOR_CAIDO");
    }

    @Test
    void aScopeThatUndoesItselfOnPurposeIsCaughtAsCompensated(WorkflowTestRuntime runtime) {
        runtime.whenTask("cobrar").thenComplete();
        runtime.whenTask("bloquear-hab").thenComplete(Map.of("precio", 350));
        runtime.whenTask("liberar-hab").thenComplete();
        runtime.whenTask("otra-tarifa").thenComplete();

        var booking = runtime.start("scope-compensate", "scope-comp-1", Map.of());

        // Only the scope was rolled back: the deposit outside it was not refunded.
        assertThat(booking).isCompleted()
                .hasCompensatedScope("reservar")
                .hasCaughtScopeError("reservar", "deshecha")
                .hasPassedSteps("otra-tarifa")
                .hasNotCompensated("cobrar");
        assertThat(runtime.invocationsOf("liberar")).hasSize(1);
        assertThat(runtime.invocationsOf("devolver")).isEmpty();
    }

    // ------------------------------------------------------------------------------- nesting, forEach

    @Test
    void anInnerScopeCatchesItsOwnErrorAndTheOuterScopeGoesOn(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenFail("SIN_DISPONIBILIDAD", false);
        runtime.whenTask("lista-espera").thenComplete();

        var stay = runtime.start("scope-nested", "scope-nested-1", Map.of());

        // The inner error was caught inside: the outer scope completed (implicitly, past the waiting list).
        assertThat(stay).isCompleted().hasNotPassedSteps("revisar", "avisar-retraso");
        var outer = runtime.childrenOf(stay, "viaje").getFirst();
        assertThat(outer).isCompleted().hasCaughtScopeError("hotel", "boundary-1").hasPassedSteps("lista-espera");
    }

    @Test
    void anErrorTheInnerScopeDoesNotCatchReachesTheOuterBoundary(WorkflowTestRuntime runtime) {
        runtime.whenTask("bloquear-hab").thenComplete();
        runtime.whenTask("traslado").thenFail("SIN_TRASLADO", false);
        runtime.whenTask("revisar").thenComplete();

        var stay = runtime.start("scope-nested", "scope-nested-2", Map.of());

        assertThat(stay).isCompleted().hasCaughtScopeError("viaje", "fallo").hasPassedSteps("revisar");
        assertThat(stay).stepExecutions("viaje").first().extracting(e -> e.getFailureCode()).isEqualTo("SIN_TRASLADO");
    }

    @Test
    void theOuterTimerInterruptsTheInnerScopeToo(WorkflowTestRuntime runtime) {
        runtime.whenTask("avisar-retraso").thenComplete();
        // bloquear-hab is not stubbed: the inner scope waits.

        var stay = runtime.start("scope-nested", "scope-nested-3", Map.of());
        runtime.advanceTime(Duration.ofHours(1));

        assertThat(stay).isCompleted().hasInterruptedScope("viaje", "plazo").hasPassedSteps("avisar-retraso");
        var outer = runtime.childrenOf(stay, "viaje").getFirst();
        assertThat(outer.status()).isEqualTo(ProcessStatus.CANCELLED);
        assertThat(runtime.childrenOf(outer, "hotel")).extracting(TestProcess::status)
                .containsExactly(ProcessStatus.CANCELLED);
    }

    @Test
    void aTimerOnAForEachScopeInterruptsEveryRoomAndRollsBackTheBookedOnes(WorkflowTestRuntime runtime) {
        runtime.whenTask("crear-hab").thenAnswer(task -> "102".equals(task.variable("room"))
                ? TaskOutcome.noReply() : TaskOutcome.complete(Map.of("roomBookingId", "B-" + task.variable("room"))));
        runtime.whenTask("avisar-retraso").thenComplete();
        runtime.whenTask("anular-hab").thenComplete();

        var reservation = runtime.start("scope-foreach", "scope-rooms-1", Map.of("rooms", List.of("101", "102")));
        assertThat(reservation).isRunning();
        runtime.advanceTime(Duration.ofHours(1));

        assertThat(reservation).isCompleted().hasInterruptedScope("habitaciones", "plazo")
                .hasPassedSteps("avisar-retraso").hasNotPassedSteps("end");
        // Room 102 was still being booked: its run rolled itself back. Room 101 was booked: its booking is
        // cancelled by the step's compensation, once.
        assertThat(runtime.childrenOf(reservation, "habitaciones")).extracting(TestProcess::status)
                .containsExactlyInAnyOrder(ProcessStatus.COMPLETED, ProcessStatus.COMPENSATED);
        assertThat(runtime.invocationsOf("anular-hab")).extracting(cancel -> cancel.variable("roomBookingId"))
                .containsExactly("B-101");
    }

    @Test
    void anErrorBoundaryOnAForEachScopeCatchesAnItemsFailure(WorkflowTestRuntime runtime) {
        runtime.whenTask("crear-hab").thenAnswer(task -> "102".equals(task.variable("room"))
                ? TaskOutcome.fail("SIN_DISPONIBILIDAD", false)
                : TaskOutcome.complete(Map.of("roomBookingId", "B-" + task.variable("room"))));
        runtime.whenTask("anular-hab").thenComplete();
        runtime.whenTask("ofrecer-alternativas").thenComplete();

        var reservation = runtime.start("scope-foreach", "scope-rooms-2", Map.of("rooms", List.of("101", "102")));

        assertThat(reservation).isCompleted().hasCaughtScopeError("habitaciones", "sin-hab")
                .hasPassedSteps("alternativas");
    }
}
