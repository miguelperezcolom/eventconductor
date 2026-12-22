package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.PublishedEvents;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The failure event rides the outbox of the transition on a database too. */
@TestPropertySource(properties = {
        "workflow.events.destinations.ops.topic=ops-events",
        "workflow.events.lifecycle.destination=ops"})
class ProcessLifecycleEventsJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired PublishedEvents published;

    @Test
    void aFailedProcessIsAnnouncedFromTheOutbox() {
        worker.on("charge", TestWorker.fail());
        createProcess("lifecycle-charge", "life-j1", new Variable("bookingId", "B-J1"));
        awaitStatus("life-j1", ProcessStatus.ERROR);
        var id = process("life-j1").getId();

        await().atMost(TIMEOUT).until(() -> published.forProcess(id).size() == 1);
        assertThat(published.forProcess(id).getFirst().eventType()).isEqualTo("io.eventconductor.process.failed");
    }
}
