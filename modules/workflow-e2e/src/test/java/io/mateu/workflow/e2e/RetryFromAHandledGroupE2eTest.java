package io.mateu.workflow.e2e;

import io.mateu.workflow.application.usecases.process.operate.*;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.application.services.ProcessOperationsService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A group failed, its work was undone and the flow took the group's onError route. A retry from the step that failed
 * must not go on over work that has been undone, nor run the normal path beside the route.
 */
class RetryFromAHandledGroupE2eTest extends AbstractE2eTest {

    @Autowired ProcessOperationsService operations;

    @Test void retryFromTheFailedStepDoesNotConfirmAReleasedRoom() {
        var key = "case-06";
        worker.on("confirm", TestWorker.failThenSucceed(1));
        worker.on("offer-alternatives", TestWorker.deferForever());
        createProcess("step-group", key);
        await().atMost(Duration.ofSeconds(10)).until(() -> worker.invocationsOf("offer-alternatives") == 1);
        assertThat(worker.invocationsOf("release-room")).isEqualTo(1);
        assertThat(worker.invocationsOf("refund-deposit")).isEqualTo(1);

        try {
            operations.retryFromStep(process(key).getId(), "confirm", "the hotel is back",
                    new io.mateu.workflow.security.AuthorizationContext("bob", List.of(), List.of()));
        } catch (ProcessOperationsService.ProcessStateConflictException refused) {
            return;   // refusing it is right
        }
        try { Thread.sleep(2000); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        var undone = worker.invocationsOf("hold-room") <= worker.invocationsOf("release-room");
        assertThat(process(key).getStatus() == ProcessStatus.COMPLETED && undone)
                .as("COMPLETED as Reserved with the room released and the deposit refunded: hold-room ran %s, release-room %s, confirm %s, done %s",
                        worker.invocationsOf("hold-room"), worker.invocationsOf("release-room"),
                        worker.invocationsOf("confirm"), step(key, "done").getStatus())
                .isFalse();
        assertThat(worker.invocationsOf("confirm")).as("confirm ran again over released work").isEqualTo(1);
    }
}
