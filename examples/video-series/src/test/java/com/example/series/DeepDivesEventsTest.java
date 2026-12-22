package com.example.series;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Season 2, deep dive 15 — PUBLISH_EVENT and SEND_MESSAGE (booking-confirmed, spa-hold): an event for whoever
 * listens, a message for the process that waits; the message carries only what it lists, and is not buffered.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesEventsTest {

    private static Map<String, Object> booking(String ref) {
        return Map.of("bookingRef", ref, "guest", "Lena Fischer", "checkIn", "2026-12-22", "deposit", "120");
    }

    private static Map<String, Object> spa(String ref) {
        return Map.of("bookingRef", ref, "guest", "Lena Fischer", "treatment", "hot stone massage",
                "checkIn", "2026-12-22");
    }

    private static void workers(WorkflowTestRuntime runtime, String confirmation) {
        runtime.whenStep("confirm-booking").thenComplete(Map.of("confirmation", confirmation));
        runtime.whenStep("spa-book-treatment").thenComplete(Map.of("treatment", "hot stone massage",
                "treatmentAt", "2026-12-22 16:00"));
    }

    @Test
    void theWorkersAreDeterministic() throws Exception {
        var handlers = new com.example.series.workers.EventMessageHandlers();
        org.assertj.core.api.Assertions.assertThat(handlers.confirmBooking().handler()
                .handle(Map.of("bookingRef", "BK-1042"), null).confirmation()).isEqualTo("CNF-1042");
        var booked = handlers.spaBookTreatment().handler()
                .handle(Map.of("treatment", "hot stone massage", "checkIn", "2026-12-22"), null);
        org.assertj.core.api.Assertions.assertThat(booked.treatmentAt()).isEqualTo("2026-12-22 16:00");
        org.assertj.core.api.Assertions.assertThat(booked.treatment()).isEqualTo("hot stone massage");
    }

    @Test
    void theEventGoesToTheDestinationAndTheMessageWakesTheWaitingSpaHold(WorkflowTestRuntime runtime) {
        workers(runtime, "CNF-T1");
        var hold = runtime.start("spa-hold", "SPA-T1", spa("BK-T1"));
        assertThat(hold).isWaitingAt("wait-booking");

        var confirmed = runtime.start("booking-confirmed", "BK-T1", booking("BK-T1"));

        assertThat(confirmed).isCompleted().hasPassedSteps("confirm-booking", "announce-confirmed", "tell-spa", "done")
                .hasVariable("confirmation", "CNF-T1").hasPublishedEvent("com.example.booking.confirmed");
        var event = runtime.publishedEvents(confirmed).getFirst();
        org.assertj.core.api.Assertions.assertThat(event.destination()).isEqualTo("bookings");
        org.assertj.core.api.Assertions.assertThat(event.key()).isEqualTo("BK-T1");
        org.assertj.core.api.Assertions.assertThat(event.data()).contains("\"confirmation\":\"CNF-T1\"");
        assertThat(hold).isCompleted().hasPassedSteps("wait-booking", "spa-book-treatment")
                .hasVariable("confirmation", "CNF-T1").hasVariable("treatmentAt", "2026-12-22 16:00")
                .doesNotHaveVariable("deposit");
    }

    @Test
    void aMessageNobodyWaitsForIsNotKept(WorkflowTestRuntime runtime) {
        workers(runtime, "CNF-T2");
        var confirmed = runtime.start("booking-confirmed", "BK-T2", booking("BK-T2"));
        assertThat(confirmed).isCompleted().hasPassedSteps("tell-spa");

        var late = runtime.start("spa-hold", "SPA-T2", spa("BK-T2"));
        assertThat(late).isWaitingAt("wait-booking");

        runtime.sendMessage("booking-confirmed", "BK-T2", Map.of("confirmation", "CNF-T2"));
        assertThat(late).isCompleted().hasVariable("confirmation", "CNF-T2");
    }
}
