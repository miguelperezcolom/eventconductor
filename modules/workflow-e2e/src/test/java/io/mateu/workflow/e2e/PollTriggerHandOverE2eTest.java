package io.mateu.workflow.e2e;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.EventTriggerService;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.PollScenario;
import io.mateu.workflow.integration.polling.PollTriggers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static io.mateu.workflow.e2e.support.TestWorker.succeed;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A polled row is dealt with only when its trigger has taken it: one read while the trigger is paused, or that the
 * trigger cannot use, is not lost, and does not hold back the others.
 */
@TestPropertySource(properties = {"workflow.poll.enabled=true", "workflow.poll.persistence=memory",
        "workflow.schedulers.background=false"})
class PollTriggerHandOverE2eTest extends AbstractE2eTest {

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired PollTriggers polls;
    @Autowired EventTriggerService triggers;
    PollScenario sheet;
    String wf;
    String t;

    static final String YAML = """
            id: %s
            name: Rows of a partner
            version: 1
            triggers:
              - id: %s
                poll:
                  every: PT5M
                  http: { connection: partner-sheet, path: /rows, auth: { credential: partner-sheet } }
                  items: body.values
                  itemId: "${item[0]}"
                businessKey: "%s"
                variables: { bookingId: "${data[0]}" }
            steps:
              - { id: start, type: START, name: Start }
              - { id: own-welcome, type: ACTION, name: Welcome, preconditionStepId: start }
              - { id: end, type: END, name: End, preconditionStepId: own-welcome }
            """;

    WorkflowDefinition def(String key) throws Exception {
        return new YAMLMapper().findAndRegisterModules().readValue(YAML.formatted(wf, t, key), WorkflowDefinition.class);
    }

    @BeforeEach
    void setUp() throws Exception {
        wf = "poll-hand-over-" + UUID.randomUUID().toString().substring(0, 8);
        t = "t-" + wf;
        sheet = new PollScenario(definitions, updateStepExecutionUseCase);
        sheet.serve(worker, t);
        worker.on("own-welcome", succeed());
        definitions.save(def(wf + "-${data[0]}"));
        sheet.rows("[[\"OLD\",\"Ana\"]]");
        poll(); // initial: skip
    }

    @AfterEach
    void stop() {
        sheet.close();
    }

    void poll() {
        polls.runNow(wf, t);
        polls.runOnce();
    }

    boolean started(String row) {
        return processRepository.findByBusinessKey(wf + "-" + row).isPresent();
    }

    @Test
    void aNewRowStartsItsProcess() {
        sheet.rows("[[\"OLD\",\"Ana\"],[\"N1\",\"Bo\"]]");
        poll();
        assertThat(started("N1")).isTrue();
    }

    /** The operator pauses the trigger while its poll is on its way, and resumes it later. */
    @Test
    void aRowReadWhileTheTriggerIsPausedStartsOnceItIsResumed() {
        sheet.rows("[[\"OLD\",\"Ana\"],[\"N1\",\"Bo\"]]");
        var inFlight = new java.util.ArrayList<io.mateu.workflow.dtos.events.integration.TaskExecutionRequested>();
        worker.on(t, (request, callback, invocation) -> inFlight.add(request));
        poll();
        assertThat(inFlight).hasSize(1);
        triggers.pause(wf, t, "ops");
        sheet.serve(worker, t);
        worker.execute(inFlight.getFirst());
        assertThat(started("N1")).as("paused: nothing starts").isFalse();
        triggers.resume(wf, t);
        poll();
        poll();
        assertThat(started("N1")).as("resumed: the row still in the sheet starts its process").isTrue();
    }

    /** A mistake in the trigger, corrected: a receipt of an error is kept apart "so a later delivery is tried again". */
    @Test
    void aRowTheTriggerCouldNotReadStartsOnceTheTriggerIsCorrected() throws Exception {
        definitions.save(def(wf + "-${data[0].substring(9)}"));
        sheet.rows("[[\"OLD\",\"Ana\"],[\"N1\",\"Bo\"]]");
        poll();
        assertThat(triggers.received(5, wf)).as("the engine recorded the error").singleElement()
                .satisfies(r -> assertThat(r.outcome().name()).isEqualTo("ERROR"));
        definitions.save(def(wf + "-${data[0]}"));
        poll();
        poll();
        assertThat(started("N1")).as("the trigger is right now and the row is still there").isTrue();
    }

    /** One item the engine refuses must not hold back the ones behind it. */
    @Test
    void oneRowTheEngineRefusesDoesNotStopTheOthers() {
        sheet.rows("[[\"OLD\",\"Ana\"],[\"" + "x".repeat(260) + "\",\"Bo\"],[\"N2\",\"Chen\"]]");
        poll();
        poll();
        poll();
        assertThat(started("N2")).isTrue();
    }
}
