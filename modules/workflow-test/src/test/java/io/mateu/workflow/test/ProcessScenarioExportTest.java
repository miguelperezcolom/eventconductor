package io.mateu.workflow.test;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.usecases.export.ExportProcessScenario;
import io.mateu.workflow.application.usecases.export.ProcessScenario;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The round trip: a process runs in the engine, is exported as a scenario ({@link ExportProcessScenario}, what
 * {@code GET /workflow/api/processes/{id}/scenario} serves), and the exported file, run by the kit, takes the same
 * path to the same end.
 */
@EventConductorTest(properties = "workflow.encryption.keys.kit=AwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwMDAwM=")
class ProcessScenarioExportTest {

    @Autowired
    ExportProcessScenario export;

    @Autowired
    LogMessageRepository logs;

    @Test
    void aProcessWithARetryAnHttpCallAFormATimerAndAMessageIsReplayedByItsExport(WorkflowTestRuntime runtime) {
        runtime.whenTask("register-claim").thenFail("REGISTRY_DOWN").thenComplete(Map.of("claimNumber", "C-7"));
        runtime.whenHttpCall("assess").thenRespond(200, "{\"verdict\":\"ok\"}", Map.of("X-Assessor", "A-1"));
        runtime.whenTask("pay-claim").thenComplete(Map.of("paymentId", "P-1"));
        var original = runtime.start("claim-replay", "claim-1", Map.of("amount", 120, "iban", "ES1200001111",
                "guest", Map.of("name", "Ann")));
        runtime.advanceTime(Duration.ofMinutes(5));
        runtime.completeUserTask(original, "approve", Map.of("approved", true, "note", "fine"));
        runtime.advanceTime(Duration.ofHours(2));
        runtime.sendMessage("docs-received", "claim-1", Map.of("docsId", "D-9"));
        assertThat(original).isCompleted();

        var exported = export.export(original.id(), null, null);
        var yaml = exported.toYaml();
        assertThat(yaml).contains("fail: \"REGISTRY_DOWN\"", "completeUserTask:", "advanceTime: \"PT1H\"", "sendMessage:")
                .doesNotContain("ES1200001111");
        assertThat(exported.maskedVariables()).containsExactly("iban");

        var replay = runtime.run(replayOf(exported, "claim-1-replay"));

        assertThat(replay).isCompleted().hasVariable("claimNumber", "C-7").hasVariable("assessment", "ok")
                .hasVariable("approved", "true").hasVariable("docsId", "D-9").hasVariable("paymentId", "P-1");
        assertThat(path(replay)).isEqualTo(path(original));
        assertThat(replay.stepExecutions("register").getFirst().getAttemptCount())
                .isEqualTo(original.stepExecutions("register").getFirst().getAttemptCount()).isEqualTo(1);
        // JSON says the same.
        assertThat(runtime.run(Scenario.parse(exported.toJson().replace("\"claim-1\"", "\"claim-1-json\""), "exported.json")
                .getFirst())).isCompleted();
    }

    @Test
    void aProcessThatFailedForGoodFailsTheSameWayWithTheSameReason(WorkflowTestRuntime runtime) {
        runtime.whenStep("charge").thenAnswer(invocation -> TaskOutcome.fail("CARD_DECLINED", "insufficient funds", false));
        var original = runtime.start("flaky-charge", "declined-1", Map.of("amount", 30));
        assertThat(original).isFailed();

        var exported = export.export(original.id(), null, null);
        assertThat(exported.toYaml()).contains("fail: \"CARD_DECLINED\"", "retryable: false", "message: \"insufficient funds\"",
                "stepStatuses:");

        var replay = runtime.run(replayOf(exported, "declined-1-replay"));

        assertThat(replay).isFailed().hasStepStatus("charge", StepExecutionStatus.ERROR);
        assertThat(reasons(replay.id())).isEqualTo(reasons(original.id())).contains("[non-retryable] CARD_DECLINED: insufficient funds");
    }

    @Test
    void aProcessStillRunningIsExportedUpToWhereItWaits(WorkflowTestRuntime runtime) {
        var original = runtime.start("approval", "waiting-1", Map.of("amount", 10));
        assertThat(original).isWaitingAt("approve");

        var exported = export.export(original.id(), null, null);
        assertThat(exported.toYaml()).contains("status: \"RUNNING\"", "waitingAt: \"approve\"", "notPassedSteps:");

        var replay = runtime.run(replayOf(exported, "waiting-1-replay"));

        assertThat(replay).isWaitingAt("approve").hasNotPassedSteps("notify");
        assertThat(replay.status()).isEqualTo(ProcessStatus.RUNNING);
    }

    /** The exported scenario, under another business key (the original still holds its own in this engine). */
    private static Scenario replayOf(ProcessScenario exported, String businessKey) {
        var parsed = Scenario.parse(exported.toYaml(), exported.fileName()).getFirst();
        var spec = (ObjectNode) parsed.spec();
        spec.put("businessKey", businessKey);
        return new Scenario(parsed.name(), parsed.source(), spec);
    }

    /** The steps a process completed, in the order they did. */
    private static List<String> path(TestProcess process) {
        return process.stepExecutions().stream()
                .filter(e -> e.getStatus() == StepExecutionStatus.COMPLETED)
                .sorted(Comparator.comparing(StepExecution::getFinishedAt).thenComparingLong(StepExecution::getOrder))
                .map(StepExecution::getStepId)
                .toList();
    }

    private List<String> reasons(String processId) {
        return logs.findByProcessId(processId).stream()
                .filter(line -> "Error".equals(line.getMessageType()))
                .map(LogMessage::getMessage)
                .toList();
    }
}
