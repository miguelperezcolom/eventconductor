package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.EventTriggerService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.PollScenario;
import io.mateu.workflow.infra.in.ui.pages.events.EventFormats;
import io.mateu.workflow.integration.polling.PollState;
import io.mateu.workflow.integration.polling.PollTriggers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;

import static io.mateu.workflow.e2e.support.TestWorker.succeed;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A polling trigger end to end, embedded: the scheduler dispatches {@code http-poll@1} as a detached task, the real
 * HTTP poll handler calls a local "partner sheet" with a stored credential, and each row seen for the first time
 * starts one process — none for the rows that were there before the first poll ({@code initial: skip}), none for a
 * row seen again. The credential appears nowhere in the processes, and the Events page shows how the poll is doing.
 */
@TestPropertySource(properties = {"workflow.poll.enabled=true", "workflow.poll.persistence=memory",
        "workflow.schedulers.background=false"})
class PollTriggerE2eTest extends AbstractE2eTest {

    static final String WORKFLOW = "poll-new-bookings";
    static final String TRIGGER = "partner-rows";

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired PollTriggers polls;
    @Autowired EventTriggerService triggers;

    PollScenario sheet;

    @BeforeEach
    void setUp() throws IOException {
        sheet = new PollScenario(definitions, updateStepExecutionUseCase);
        sheet.serve(worker, TRIGGER);
        worker.on("welcome", succeed());
    }

    @AfterEach
    void stop() {
        sheet.close();
    }

    private void poll() {
        polls.runNow(WORKFLOW, TRIGGER);
        polls.runOnce();
    }

    private long processesOfTheWorkflow() {
        return processRepository.findAll().stream()
                .filter(p -> WORKFLOW.equals(p.getWorkflowDefinitionId())).count();
    }

    @Test
    void eachNewRowStartsOneProcessAndNothingElseDoes() {
        sheet.rows("[[\"PB-1\",\"Ana\",\"2026-12-01\"],[\"PB-2\",\"Bo\",\"2026-12-02\"]]");
        poll();

        assertThat(processesOfTheWorkflow()).as("initial: skip — the rows already there start nothing").isZero();
        var first = polls.state(WORKFLOW, TRIGGER).orElseThrow();
        assertThat(first.lastOutcome()).isEqualTo(PollState.Outcome.OK);
        assertThat(first.cursor()).isEqualTo("2026-12-02");
        assertThat(sheet.requests).containsExactly("/sheet/rows?since=");
        assertThat(sheet.authorizations).containsExactly("Bearer " + PollScenario.TOKEN);

        sheet.rows("[[\"PB-1\",\"Ana\",\"2026-12-01\"],[\"PB-2\",\"Bo\",\"2026-12-02\"],[\"PB-3\",\"Chen\",\"2026-12-03\"]]");
        poll();

        assertThat(sheet.requests).last().isEqualTo("/sheet/rows?since=2026-12-02");
        var started = process("partner-booking-PB-3");
        assertThat(started.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(started.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("bookingId", "PB-3"),
                        org.assertj.core.groups.Tuple.tuple("guest", "Chen"));
        assertThat(processesOfTheWorkflow()).isEqualTo(1);

        poll();
        assertThat(processesOfTheWorkflow()).as("a row seen again starts nothing").isEqualTo(1);

        var state = polls.state(WORKFLOW, TRIGGER).orElseThrow();
        assertThat(state.consecutiveFailures()).isZero();
        assertThat(state.cursor()).isEqualTo("2026-12-03");
        assertThat(started.getVariables().toString()).doesNotContain(PollScenario.TOKEN);
        assertThat(logsOf("partner-booking-PB-3")).noneMatch(line -> line.contains(PollScenario.TOKEN));

        var view = triggers.list(WORKFLOW, null).getFirst();
        assertThat(EventFormats.destination(view)).startsWith("poll every PT5M — last poll").contains("OK: 3 found, 0 started");
        assertThat(triggers.received(10, WORKFLOW)).singleElement()
                .satisfies(receipt -> assertThat(receipt.eventSource()).isEqualTo("poll://poll-new-bookings/partner-rows"));
    }

    @Test
    void aFailingPollBacksOffAndIsReportedAndAPausedOneIsNotPolled() {
        worker.on(TRIGGER, (request, callback, invocation) -> {
            throw new IllegalStateException("the partner sheet answered 503");
        });
        poll();
        var failed = polls.state(WORKFLOW, TRIGGER).orElseThrow();
        assertThat(failed.lastOutcome()).isEqualTo(PollState.Outcome.FAILED);
        assertThat(failed.lastError()).contains("the partner sheet answered 503");
        assertThat(failed.consecutiveFailures()).isEqualTo(1);
        assertThat(failed.nextRunAt()).isAfter(failed.lastRunAt());
        assertThat(EventFormats.destination(triggers.list(WORKFLOW, null).getFirst())).contains("FAILING 1×");

        triggers.pause(WORKFLOW, TRIGGER, "ops");
        polls.runNow(WORKFLOW, TRIGGER);
        assertThat(polls.runOnce()).isZero();
        triggers.resume(WORKFLOW, TRIGGER);
    }
}
