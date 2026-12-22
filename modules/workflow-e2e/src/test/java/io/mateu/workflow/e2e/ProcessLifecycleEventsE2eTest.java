package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ExternalEventRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.PublishedEvents;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** {@code workflow.events.lifecycle.*}: a process that fails is announced on a destination, once per failure. */
@TestPropertySource(properties = {
        "workflow.events.destinations.ops.topic=ops-events",
        "workflow.events.lifecycle.destination=ops",
        "workflow.events.lifecycle.statuses=ERROR,COMPENSATION_FAILED,CANCELLED"})
class ProcessLifecycleEventsE2eTest extends AbstractE2eTest {

    @Autowired PublishedEvents published;

    @Test
    void aFailedProcessIsAnnouncedOncePerFailure() {
        worker.on("charge", TestWorker.fail());
        createProcess("lifecycle-charge", "life-1", new Variable("bookingId", "B-1"));
        assertThat(process("life-1").getStatus()).isEqualTo(ProcessStatus.ERROR);
        var id = process("life-1").getId();

        await().atMost(Duration.ofSeconds(5)).until(() -> published.forProcess(id).size() == 1);
        ExternalEventRequested event = published.forProcess(id).getFirst();
        assertThat(event.destination()).isEqualTo("ops");
        assertThat(event.eventType()).isEqualTo("io.eventconductor.process.failed");
        assertThat(event.key()).isEqualTo(id);
        assertThat(event.businessKey()).isEqualTo("life-1");
        assertThat(event.data()).contains("\"status\":\"ERROR\"", "\"previousStatus\":\"RUNNING\"",
                "\"workflowDefinitionId\":\"lifecycle-charge\"").doesNotContain("B-1");

        // Retried, it fails again: a second event, with an id of its own.
        retryProcessUseCase.handle(new RetryProcessCommand(id));
        await().atMost(Duration.ofSeconds(5)).until(() -> published.forProcess(id).size() == 2);
        assertThat(published.forProcess(id).get(1).eventId()).isNotEqualTo(event.eventId());

        // Cancelled (listed here too), it is announced as such.
        cancelProcessUseCase.handle(new CancelProcessCommand(id));
        await().atMost(Duration.ofSeconds(5)).until(() -> published.forProcess(id).size() == 3);
        assertThat(published.forProcess(id).get(2).eventType()).isEqualTo("io.eventconductor.process.cancelled");
    }

    @Test
    void aProcessThatCompletesIsNotAnnouncedUnlessListed() {
        worker.on("charge", TestWorker.succeed());
        createProcess("lifecycle-charge", "life-2", new Variable("bookingId", "B-2"));
        assertThat(process("life-2").getStatus()).isEqualTo(ProcessStatus.COMPLETED);

        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2)).until(() ->
                published.forProcess(process("life-2").getId()).isEmpty());
    }
}
