package io.mateu.workflow.application.services;

import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.events.integration.ExternalEventRequested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProcessLifecycleEventsTest {

    private static Process process(ProcessStatus status) {
        return Process.builder().id("p-1").businessKey("ORDER-1").workflowDefinitionId("orders")
                .workflowDefinitionVersion(2).status(status).build();
    }

    @Test
    void offWithoutADestination() {
        var events = new ProcessLifecycleEvents("", List.of("ERROR"), "io.eventconductor.process.");
        assertThat(events.isEnabled()).isFalse();
        var process = process(ProcessStatus.ERROR);
        events.emitIfChanged(process, ProcessStatus.RUNNING);
        assertThat(process.popEvents()).isEmpty();
    }

    @Test
    void aTransitionIntoAListedStatusQueuesOneEvent() {
        var events = new ProcessLifecycleEvents("ops", List.of("ERROR", "COMPENSATION_FAILED"), "io.eventconductor.process.");
        var process = process(ProcessStatus.ERROR);

        events.emitIfChanged(process, ProcessStatus.RUNNING);
        events.emitIfChanged(process(ProcessStatus.ERROR), ProcessStatus.ERROR);   // no change: nothing

        var queued = process.popEvents();
        assertThat(queued).singleElement().isInstanceOfSatisfying(ExternalEventRequested.class, event -> {
            assertThat(event.destination()).isEqualTo("ops");
            assertThat(event.eventType()).isEqualTo("io.eventconductor.process.failed");
            assertThat(event.key()).isEqualTo("p-1");
            assertThat(event.eventId()).startsWith("p-1-failed-");
            assertThat(event.data()).contains("\"businessKey\":\"ORDER-1\"", "\"workflowDefinitionVersion\":2",
                    "\"previousStatus\":\"RUNNING\"");
        });
        var completed = process(ProcessStatus.COMPLETED);
        events.emitIfChanged(completed, ProcessStatus.RUNNING);
        assertThat(completed.popEvents()).isEmpty();
    }

    @Test
    void unknownOrNonFinalStatusesAreIgnored() {
        var events = new ProcessLifecycleEvents("ops", List.of("RUNNING", "nope", "cancelled"), "x.");
        var running = process(ProcessStatus.RUNNING);
        events.emitIfChanged(running, null);
        assertThat(running.popEvents()).isEmpty();
        var cancelled = process(ProcessStatus.CANCELLED);
        events.emitIfChanged(cancelled, ProcessStatus.RUNNING);
        assertThat(cancelled.popEvents()).singleElement().extracting(e -> ((ExternalEventRequested) e).eventType())
                .isEqualTo("x.cancelled");
    }

    @Test
    void theAnnouncerReadsThePreviousStatusWhenOnlyLifecycleEventsAreOn() {
        var announcer = new ProcessStatusAnnouncer(false, null);
        assertThat(announcer.isEnabled()).isFalse();
        announcer.setLifecycleEvents(new ProcessLifecycleEvents("ops", List.of("ERROR"), "p."));
        assertThat(announcer.isEnabled()).isTrue();
        var process = process(ProcessStatus.ERROR);
        announcer.announceIfChanged(process, ProcessStatus.RUNNING);
        assertThat(process.popEvents()).singleElement().isInstanceOf(ExternalEventRequested.class);
    }
}
