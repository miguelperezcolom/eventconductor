package io.mateu.workflow.application.usecases.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** A process, as the engine kept it, turned into a test-kit scenario: one test per kind of step and of wait. */
class ProcessScenarioBuilderTest {

    static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 1, 9, 0);

    WorkflowDefinition definition;
    Process process;
    final List<StepExecution> executions = new ArrayList<>();
    final List<LogMessage> logs = new ArrayList<>();

    // ---------------------------------------------------------------- tasks

    @Test
    void aTasksFailuresAndRetriesAreItsAnswersInOrderAndItsBackoffsMoveTheClock() {
        given("""
                id: charge-flow
                name: Charge
                version: 3
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: charge, type: ACTION, name: Charge, topic: charge-card, retries: 3, outputVariables: [chargeId], preconditionStepId: start}
                  - {id: end, type: END, name: End, preconditionStepId: charge}
                """, ProcessStatus.COMPLETED, Map.of("amount", "120", "chargeId", "ch_1"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of("amount", "120"));
        var charge = exec("charge", StepExecutionStatus.COMPLETED, 3, 3, Map.of("amount", "120"));
        exec("end", StepExecutionStatus.COMPLETED, 3, 3, Map.of("amount", "120", "chargeId", "ch_1"));
        log(charge, 0, "Error", "GATEWAY_DOWN");
        log(charge, 0, "Info", "Auto-retry attempt 1 for step charge scheduled in 1000 ms (at x)");
        log(charge, 1, "Info", "Backoff elapsed; re-dispatching step charge (attempt 1)");
        log(charge, 1, "Error", "GATEWAY_DOWN: the bank did not answer");
        log(charge, 1, "Info", "Auto-retry attempt 2 for step charge scheduled in 2000 ms (at x)");
        log(charge, 3, "Info", "Backoff elapsed; re-dispatching step charge (attempt 2)");
        log(charge, 3, "Info", "Task status changed to COMPLETED");

        var scenario = export(ProcessScenarioOptions.defaults());
        var body = scenario.document().body();

        assertThat(body.get("workflow")).isEqualTo("charge-flow");
        assertThat(body.get("businessKey")).isEqualTo("bk-1");
        assertThat(body.get("variables")).isEqualTo(Map.of("amount", 120));
        assertThat((String) body.get("description")).contains("v3");
        assertThat(section(body, "steps").get("charge")).isEqualTo(List.of(
                Map.of("fail", "GATEWAY_DOWN"),
                Map.of("fail", "GATEWAY_DOWN", "message", "the bank did not answer"),
                Map.of("complete", Map.of("chargeId", "ch_1"))));
        // 1 s of backoff given 1.5 s (rounded up to 2), then 2 s given 3: the clock moves 5 s in all.
        assertThat(body.get("then")).isEqualTo(List.of(Map.of("advanceTime", "PT5S")));
        var expect = section(body, "expect");
        assertThat(expect.get("status")).isEqualTo("COMPLETED");
        assertThat(expect.get("passedSteps")).isEqualTo(List.of("charge"));
        assertThat(expect.get("variables")).isEqualTo(Map.of("chargeId", "ch_1"));
        assertThat(expect.get("invocations")).isEqualTo(Map.of("charge", 3));
        assertThat(scenario.document().comments().getFirst()).contains("process p-1 (COMPLETED)", "charge-flow v3", "bk-1");
        assertThat(scenario.fileName()).isEqualTo("charge-flow-bk-1.yaml");
        assertThat(scenario.toYaml()).startsWith("# Exported by EventConductor").contains("workflow: \"charge-flow\"");
    }

    @Test
    void aFinalFailureIsNotRetryableAndTheStepItFailedAtIsExpected() {
        given(CHARGE, ProcessStatus.ERROR, Map.of("amount", "5"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of("amount", "5"));
        var charge = exec("charge", StepExecutionStatus.ERROR, 0, 0, Map.of("amount", "5"));
        exec("end", StepExecutionStatus.CREATED, null, null, Map.of());
        log(charge, 0, "Error", "[non-retryable] CARD_DECLINED: no funds");

        var body = export(ProcessScenarioOptions.defaults()).document().body();

        assertThat(section(body, "steps").get("charge"))
                .isEqualTo(Map.of("fail", "CARD_DECLINED", "retryable", false, "message", "no funds"));
        var expect = section(body, "expect");
        assertThat(expect.get("status")).isEqualTo("ERROR");
        assertThat(expect.get("stepStatuses")).isEqualTo(Map.of("charge", "ERROR"));
        assertThat(expect).doesNotContainKeys("passedSteps", "invocations", "then");
    }

    @Test
    void aFailureWithNothingSaidAboutItIsStillAFailure() {
        given(CHARGE, ProcessStatus.ERROR, Map.of());
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        var charge = exec("charge", StepExecutionStatus.ERROR, 0, 0, Map.of());
        log(charge, 0, "Error", "Task status changed to ERROR");
        var other = exec("charge", StepExecutionStatus.ERROR, 0, 0, Map.of());
        other = other.withFailureNonRetryable(true);
        executions.set(executions.size() - 1, other);

        var steps = section(export(ProcessScenarioOptions.defaults()).document().body(), "steps");

        assertThat(steps.get("charge")).isEqualTo(List.of(Map.of("fail", "FAILED"), Map.of("fail", "FAILED", "retryable", false)));
    }

    @Test
    void aTimedOutTaskNeverAnswersAndTheClockPassesItsTimeout() {
        given("""
                id: slow
                name: Slow
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: call, type: ACTION, name: Call, topic: supplier, timeout: 60000, preconditionStepId: start}
                  - {id: end, type: END, name: End, preconditionStepId: call}
                """, ProcessStatus.ERROR, Map.of());
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        var call = exec("call", StepExecutionStatus.TIMEOUT, 0, 61, Map.of());
        log(call, 61, "Error", "Step timed out after PT1M");

        var body = export(ProcessScenarioOptions.defaults()).document().body();

        assertThat(section(body, "steps").get("call")).isEqualTo(Map.of("timeout", true));
        assertThat(body.get("then")).isEqualTo(List.of(Map.of("advanceTime", "PT1M1S")));
        assertThat(section(body, "expect").get("stepStatuses")).isEqualTo(Map.of("call", "TIMEOUT"));
    }

    @Test
    void aStatusTimeoutWithoutItsLogLineStillMovesTheClock() {
        given("""
                id: wait
                name: Wait
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: approve, type: USER_TASK, name: Approve, formId: f, timeout: 120000, preconditionStepId: start}
                """, ProcessStatus.ERROR, Map.of());
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        exec("approve", StepExecutionStatus.TIMEOUT, 0, 121, Map.of());

        var body = export(ProcessScenarioOptions.defaults()).document().body();

        assertThat(body.get("then")).isEqualTo(List.of(Map.of("advanceTime", "PT2M1S")));
        assertThat(section(body, "expect").get("stepStatuses")).isEqualTo(Map.of("approve", "TIMEOUT"));
    }

    @Test
    void anOutputMappingOfPlainNamesIsInvertedAndAnyOtherIsSaidSo() {
        given("""
                id: mapped
                name: Mapped
                steps:
                  - {id: start, type: START, name: Start}
                  - id: quote
                    type: ACTION
                    name: Quote
                    topic: quote
                    preconditionStepId: start
                    output: {total: "amount", currency: "result.cur", label: "amount + ' ' + cur"}
                """, ProcessStatus.COMPLETED, Map.of("total", "10", "currency", "EUR", "label", "10 EUR"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        exec("quote", StepExecutionStatus.COMPLETED, 0, 0, Map.of());

        var scenario = export(ProcessScenarioOptions.defaults());

        assertThat(section(scenario.document().body(), "steps").get("quote"))
                .isEqualTo(Map.of("complete", Map.of("amount", 10, "cur", "EUR", "label", "10 EUR")));
        assertThat(scenario.notes()).anyMatch(note -> note.contains("cannot be inverted"));
    }

    // ---------------------------------------------------------------- calls out

    @Test
    void anHttpCallsResponsesAreRebuiltFromItsOutputPathsAndItsFailuresFromTheirCodes() {
        given("""
                id: pay
                name: Pay
                steps:
                  - {id: start, type: START, name: Start}
                  - id: pay
                    type: HTTP_CALL
                    name: Pay
                    retries: 3
                    preconditionStepId: start
                    http:
                      url: https://pay.example.com/charges
                      method: POST
                      output: {chargeId: body.charge.id, chargeStatus: status, location: headers.Location, first: "body.items[0]"}
                """, ProcessStatus.COMPLETED, Map.of("chargeId", "ch_9", "chargeStatus", "201", "location", "/c/9", "first", "x"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        var pay = exec("pay", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        log(pay, 0, "Error", "HTTP_503: busy");
        log(pay, 0, "Error", "HTTP_IO: connection refused");
        log(pay, 0, "Error", "HTTP_FORBIDDEN_HOST: not allowed");

        var scenario = export(ProcessScenarioOptions.defaults());

        assertThat(section(scenario.document().body(), "http").get("pay")).isEqualTo(List.of(
                Map.of("status", 503, "body", "busy"),
                Map.of("ioError", true),
                Map.of("ioError", true),
                Map.of("status", 201, "body", Map.of("charge", Map.of("id", "ch_9")), "headers", Map.of("Location", "/c/9"))));
        assertThat(scenario.notes()).anyMatch(note -> note.contains("HTTP_FORBIDDEN_HOST"))
                .anyMatch(note -> note.contains("body.items[0]"));
    }

    @Test
    void aCallThatWaitsForAReplyMessageIsSaidToNeedOne() {
        given("""
                id: pay-async
                name: Pay async
                steps:
                  - {id: start, type: START, name: Start}
                  - id: pay
                    type: HTTP_CALL
                    name: Pay
                    preconditionStepId: start
                    http: {url: "https://pay.example.com", method: POST}
                    awaitReply: {messageName: paid, correlationExpression: businessKey}
                """, ProcessStatus.COMPLETED, Map.of());
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        exec("pay", StepExecutionStatus.COMPLETED, 0, 5, Map.of());

        var scenario = export(ProcessScenarioOptions.defaults());

        assertThat(section(scenario.document().body(), "http").get("pay")).isEqualTo(Map.of());
        assertThat(scenario.notes()).anyMatch(note -> note.contains("waits for a reply message"));
    }

    @Test
    void aModelsAndAnAgentsAnswersAndFailures() {
        given("""
                id: triage
                name: Triage
                steps:
                  - {id: start, type: START, name: Start}
                  - id: triage
                    type: LLM_CALL
                    name: Triage
                    preconditionStepId: start
                    llm: {connection: claude, prompt: "${complaint}", outputVariable: answer}
                  - id: classify
                    type: LLM_CALL
                    name: Classify
                    preconditionStepId: triage
                    llm: {connection: claude, prompt: "${complaint}", output: {category: json.kind.name, odd: "json.items[0]"}}
                  - id: assess
                    type: AGENT
                    name: Assess
                    preconditionStepId: classify
                    agent: {ref: assessor, taskPrompt: "Assess", outputVariable: assessment}
                """, ProcessStatus.COMPLETED, Map.of("answer", "{\"category\":\"noise\"}", "category", "noise", "odd", "1",
                "assessment", "{\"decision\":\"accept\"}"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        var triage = exec("triage", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        log(triage, 0, "Error", "[non-retryable] LLM_RATE_LIMITED");
        exec("classify", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        var assess = exec("assess", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        log(assess, 0, "Error", "AGENT_FAILED: no tools");

        var scenario = export(ProcessScenarioOptions.defaults());
        var body = scenario.document().body();

        assertThat(section(body, "llm").get("triage")).isEqualTo(List.of(
                Map.of("fail", "LLM_RATE_LIMITED", "retryable", false),
                Map.of("answer", Map.of("category", "noise"))));
        assertThat(section(body, "llm").get("classify")).isEqualTo(Map.of("answer", Map.of("kind", Map.of("name", "noise"))));
        assertThat(section(body, "agents").get("assess")).isEqualTo(List.of(
                Map.of("fail", "AGENT_FAILED", "message", "no tools"),
                Map.of("output", Map.of("decision", "accept"))));
        assertThat(scenario.notes()).anyMatch(note -> note.contains("json.items[0]"));
    }

    @Test
    void aRuleRunsForRealUnlessAskedToBeStubbed() {
        given("""
                id: price
                name: Price
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: rate, type: RULE, name: Rate, ruleId: rates, outputVariables: [rate], preconditionStepId: start}
                """, ProcessStatus.COMPLETED, Map.of("rate", "0.2"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        exec("rate", StepExecutionStatus.COMPLETED, 0, 0, Map.of());

        var real = export(ProcessScenarioOptions.defaults());
        var stubbed = export(new ProcessScenarioOptions(false, null, List.of(), null, List.of(), true));

        assertThat(real.document().body()).doesNotContainKey("steps");
        assertThat(real.notes()).anyMatch(note -> note.contains("RULE step 'rate' runs for real"));
        assertThat(section(stubbed.document().body(), "steps").get("rate")).isEqualTo(Map.of("complete", Map.of("rate", 0.2)));
    }

    // ---------------------------------------------------------------- people, messages, time

    @Test
    void aFormAMessageAndATimerAreThenActionsAndARunningProcessWaitsWhereItIs() {
        given("""
                id: claim
                name: Claim
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: approve, type: USER_TASK, name: Approve, formId: approval, preconditionStepId: start}
                  - {id: cool-off, type: TIMER, name: Cool off, duration: 3600000, preconditionStepId: approve}
                  - {id: docs, type: WAIT_FOR_MESSAGE, name: Docs, messageName: docs, correlationExpression: bookingRef, messageVariables: [docsId], preconditionStepId: cool-off}
                  - {id: notify, type: ACTION, name: Notify, topic: notify, preconditionStepId: docs}
                  - {id: archive, type: ACTION, name: Archive, topic: archive, preconditionStepId: notify}
                  - {id: end, type: END, name: End, preconditionStepId: archive}
                """, ProcessStatus.RUNNING, Map.of("guest", "{\"name\":\"Ann\"}", "bookingRef", "R-9", "approved", "true",
                "note", "ok", "docsId", "D-1"));
        var start = Map.of("guest", "{\"name\":\"Ann\"}", "bookingRef", "R-9");
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, start);
        exec("approve", StepExecutionStatus.COMPLETED, 0, 300, with(start, "formId", "approval", "__task", "{}"));
        var afterApproval = with(start, "approved", "true", "note", "ok");
        var timer = exec("cool-off", StepExecutionStatus.COMPLETED, 300, 3900, afterApproval);
        log(timer, 3900, "Info", "Timer fired, was due at x");
        var docs = exec("docs", StepExecutionStatus.COMPLETED, 3900, 4000, afterApproval);
        log(docs, 4000, "Info", "Message 'docs' correlated with key 'R-9'");
        exec("notify", StepExecutionStatus.PENDING, 4000, null, with(afterApproval, "docsId", "D-1"));
        exec("archive", StepExecutionStatus.CREATED, null, null, Map.of());

        var body = export(ProcessScenarioOptions.defaults()).document().body();

        assertThat(body.get("variables")).isEqualTo(Map.of("guest", Map.of("name", "Ann"), "bookingRef", "R-9"));
        assertThat(body.get("then")).isEqualTo(List.of(
                Map.of("completeUserTask", Map.of("step", "approve", "values", Map.of("approved", true, "note", "ok"))),
                Map.of("advanceTime", "PT1H"),
                Map.of("sendMessage", Map.of("name", "docs", "correlationKey", "R-9", "variables", Map.of("docsId", "D-1")))));
        assertThat(section(body, "steps").get("notify")).isEqualTo(Map.of("timeout", true));
        var expect = section(body, "expect");
        assertThat(expect.get("status")).isEqualTo("RUNNING");
        assertThat(expect.get("waitingAt")).isEqualTo("notify");
        assertThat(expect.get("passedSteps")).isEqualTo(List.of("approve", "cool-off", "docs"));
        assertThat(expect.get("notPassedSteps")).isEqualTo(List.of("archive"));
        assertThat(expect.get("variables")).isEqualTo(Map.of("approved", true, "note", "ok", "docsId", "D-1"));
    }

    @Test
    void aMessageOnTheBusinessKeyNamesNoKeyAndAPausedProcessIsExpectedRunning() {
        given("""
                id: stay
                name: Stay
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: confirm, type: WAIT_FOR_MESSAGE, name: Confirm, messageName: confirmed, correlationExpression: businessKey, preconditionStepId: start}
                  - {id: a, type: USER_TASK, name: A, formId: f, preconditionStepId: confirm}
                  - {id: b, type: USER_TASK, name: B, formId: f, preconditionStepId: confirm}
                """, ProcessStatus.PAUSED, Map.of("ok", "yes"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());
        var confirm = exec("confirm", StepExecutionStatus.COMPLETED, 0, 10, Map.of());
        log(confirm, 10, "Info", "Message 'confirmed' correlated with key 'bk-1'");
        exec("a", StepExecutionStatus.PENDING, 10, null, Map.of("ok", "yes"));
        exec("b", StepExecutionStatus.PENDING, 10, null, Map.of("ok", "yes"));
        logs.add(new LogMessage(UUID.randomUUID().toString(), T0.plusSeconds(20), "p-1", null, "Info",
                "[pause] by bob: paused", "operator:bob"));
        logs.add(new LogMessage(UUID.randomUUID().toString(), T0.plusSeconds(20), "p-1", executions.get(2).getId(), "Info",
                "[complete-step] by bob: a", "operator:bob"));

        var scenario = export(ProcessScenarioOptions.defaults());
        var body = scenario.document().body();

        assertThat(body.get("then")).isEqualTo(List.of(Map.of("sendMessage", Map.of("name", "confirmed", "variables", Map.of("ok", "yes")))));
        assertThat(section(body, "expect").get("status")).isEqualTo("RUNNING");
        assertThat(section(body, "expect").get("waitingAt")).isEqualTo(List.of("a", "b"));
        assertThat(scenario.notes()).anyMatch(note -> note.contains("PAUSED"))
                .anyMatch(note -> note.contains("an operator acted on step 'a'"));
        assertThat(scenario.toYaml()).contains("# Not replayed as it happened:");
    }

    @Test
    void aTimerUntilADateIsSaidToDependOnWhenTheTestStarts() {
        given("""
                id: until
                name: Until
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: wait, type: TIMER, name: Wait, untilVariable: checkIn, preconditionStepId: start}
                """, ProcessStatus.COMPLETED, Map.of("checkIn", "2026-12-02T09:00:00"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of("checkIn", "2026-12-02T09:00:00"));
        exec("wait", StepExecutionStatus.COMPLETED, 0, 86400, Map.of("checkIn", "2026-12-02T09:00:00"));

        var scenario = export(ProcessScenarioOptions.defaults());

        assertThat(scenario.document().body().get("then")).isEqualTo(List.of(Map.of("advanceTime", "PT24H")));
        assertThat(scenario.notes()).anyMatch(note -> note.contains("waits until a date"));
    }

    // ---------------------------------------------------------------- sensitive values

    @Test
    void sensitiveValuesArePlaceholdersOfTheSameShapeListedInTheHeaderAndNeverAsserted() {
        givenSensitive(ProcessStatus.COMPLETED);

        var scenario = export(ProcessScenarioOptions.defaults());
        var body = scenario.document().body();

        assertThat(body.get("variables")).isEqualTo(Map.of(
                "iban", "••••",
                "card", Map.of("number", "••••", "cvv", 0, "tags", List.of("••••", "••••"), "valid", false),
                "amount", 5));
        assertThat(section(body, "steps").get("tokenize")).isEqualTo(Map.of("complete", Map.of("cardToken", "••••")));
        assertThat(section(body, "expect").get("variables")).isEqualTo(Map.of("receipt", "R-1"));
        assertThat(scenario.maskedVariables()).containsExactly("card", "cardToken", "iban");
        assertThat(scenario.sensitiveIncluded()).isFalse();
        assertThat(scenario.toYaml()).contains("# Masked — placeholders of the same type").contains("card, cardToken, iban")
                .doesNotContain("ES12").doesNotContain("4111").doesNotContain("tok_1");
    }

    @Test
    void sensitiveValuesInClearOnlyWhenAskedAndAMaskPatternHidesMore() {
        givenSensitive(ProcessStatus.COMPLETED);

        var clear = export(new ProcessScenarioOptions(true, "chargeback CB-1", List.of("amount", "rec*"), null, List.of(), false));
        var body = clear.document().body();

        assertThat(body.get("variables")).isEqualTo(Map.of(
                "iban", "ES12",
                "card", Map.of("number", "4111", "cvv", 123, "tags", List.of("a", "b"), "valid", true),
                "amount", 0));
        assertThat(section(body, "expect").get("variables")).isEqualTo(Map.of("cardToken", "tok_1"));
        assertThat(clear.maskedVariables()).containsExactly("amount", "receipt");
        assertThat(clear.sensitiveIncluded()).isTrue();
        assertThat(clear.toYaml()).contains("Sensitive values are included in clear");
    }

    // ---------------------------------------------------------------- expectations, formats

    @Test
    void theVariablesExpectAssertsAreConfigurable() {
        given(CHARGE, ProcessStatus.COMPLETED, Map.of("amount", "5", "chargeId", "ch_1", "__http", "{}"));
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of("amount", "5"));
        exec("charge", StepExecutionStatus.COMPLETED, 0, 0, Map.of("amount", "5"));

        assertThat(expectVariables(ProcessScenarioOptions.ExpectVariables.NONE, List.of())).isNull();
        assertThat(expectVariables(ProcessScenarioOptions.ExpectVariables.ALL, List.of()))
                .isEqualTo(Map.of("amount", 5, "chargeId", "ch_1"));
        assertThat(expectVariables(null, List.of("amount"))).isEqualTo(Map.of("amount", 5));
        var missing = export(new ProcessScenarioOptions(false, null, List.of(), null, List.of("nope"), false));
        assertThat(missing.notes()).anyMatch(note -> note.contains("'nope'"));
    }

    @Test
    void theChangedVariablesAreCapped() {
        var variables = new LinkedHashMap<String, String>();
        for (int i = 0; i < 30; i++) {
            variables.put("v" + i, "x" + i);
        }
        given(CHARGE, ProcessStatus.COMPLETED, variables);
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());

        var scenario = export(ProcessScenarioOptions.defaults());

        assertThat(section(scenario.document().body(), "expect").get("variables"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP).hasSize(ProcessScenarioOptions.MAX_CHANGED_VARIABLES);
        assertThat(scenario.notes()).anyMatch(note -> note.contains("first 25"));
    }

    @Test
    void aProcessNoStepOfWhichStartedStartsFromItsVariables() {
        given(CHARGE, ProcessStatus.PENDING, Map.of("amount", "5"));
        exec("start", StepExecutionStatus.CREATED, null, null, Map.of());

        var scenario = export(ProcessScenarioOptions.defaults());

        assertThat(scenario.document().body().get("variables")).isEqualTo(Map.of("amount", 5));
        assertThat(scenario.notes()).anyMatch(note -> note.contains("no step of the process has started"));
    }

    @Test
    void jsonFoldsTheHeaderIntoTheDescription() throws Exception {
        given(CHARGE, ProcessStatus.COMPLETED, Map.of());
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, Map.of());

        var scenario = export(ProcessScenarioOptions.defaults());
        var json = new ObjectMapper().readTree(scenario.toJson());

        assertThat(json.get("description").asText()).contains("Exported from process p-1").contains("Exported by EventConductor");
        assertThat(json.fieldNames().next()).isEqualTo("name");
        assertThat(scenario.jsonFileName()).isEqualTo("charge-flow-bk-1.json");
    }

    @Test
    void storedValuesAreTypedOnlyWhenTheyReadBackTheSame() {
        assertThat(ProcessScenarioBuilder.typed("120")).isEqualTo(120);
        assertThat(ProcessScenarioBuilder.typed("007")).isEqualTo("007");
        assertThat(ProcessScenarioBuilder.typed("true")).isEqualTo(true);
        assertThat(ProcessScenarioBuilder.typed("[1,2]")).isEqualTo(List.of(1, 2));
        assertThat(ProcessScenarioBuilder.typed("{oops")).isEqualTo("{oops");
        assertThat(ProcessScenarioBuilder.typed("  ")).isEqualTo("  ");
        assertThat(ProcessScenarioBuilder.typed(null)).isNull();
        assertThat(ProcessScenarioBuilder.placeholder(null)).isNull();
        assertThat(ProcessScenarioOptions.ExpectVariables.of(" all ")).isEqualTo(ProcessScenarioOptions.ExpectVariables.ALL);
        assertThat(ProcessScenarioOptions.list(" a, ,b ")).containsExactly("a", "b");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ProcessScenarioOptions.ExpectVariables.of("some"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("none, changed, all");
    }

    // ---------------------------------------------------------------- fixtures

    static final String CHARGE = """
            id: charge-flow
            name: Charge
            steps:
              - {id: start, type: START, name: Start}
              - {id: charge, type: ACTION, name: Charge, topic: charge-card, outputVariables: [chargeId], preconditionStepId: start}
              - {id: end, type: END, name: End, preconditionStepId: charge}
            """;

    private void givenSensitive(ProcessStatus status) {
        given("""
                id: card-payment
                name: Card payment
                sensitiveVariables: [iban, "card*"]
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: tokenize, type: ACTION, name: Tokenize, topic: tokenize, outputVariables: [cardToken], preconditionStepId: start}
                  - {id: pay, type: ACTION, name: Pay, topic: pay, outputVariables: [receipt], preconditionStepId: tokenize}
                """, status, Map.of("iban", "ES12", "card", "{\"number\":\"4111\",\"cvv\":123,\"tags\":[\"a\",\"b\"],\"valid\":true}",
                "amount", "5", "cardToken", "tok_1", "receipt", "R-1"));
        var start = Map.of("iban", "ES12", "card", "{\"number\":\"4111\",\"cvv\":123,\"tags\":[\"a\",\"b\"],\"valid\":true}",
                "amount", "5");
        exec("start", StepExecutionStatus.COMPLETED, 0, 0, start);
        exec("tokenize", StepExecutionStatus.COMPLETED, 0, 0, start);
        exec("pay", StepExecutionStatus.COMPLETED, 0, 0, with(start, "cardToken", "tok_1"));
    }

    private Object expectVariables(ProcessScenarioOptions.ExpectVariables which, List<String> names) {
        return section(export(new ProcessScenarioOptions(false, null, List.of(), which, names, false)).document().body(),
                "expect").get("variables");
    }

    private void given(String yaml, ProcessStatus status, Map<String, String> variables) {
        try {
            definition = new YAMLMapper().readValue(yaml, WorkflowDefinition.class);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        var list = new ArrayList<Variable>();
        variables.forEach((name, value) -> list.add(new Variable(name, value)));
        process = Process.create("p-1", definition, "bk-1", list).withStatus(status).withStarted(T0)
                .withFinished(status == ProcessStatus.RUNNING ? null : T0.plusHours(2));
    }

    private StepExecution exec(String stepId, StepExecutionStatus status, Integer startedAt, Integer finishedAt,
                               Map<String, String> variables) {
        var step = definition.steps().stream().filter(s -> s.id().equals(stepId)).findFirst().orElseThrow();
        var list = new ArrayList<Variable>();
        variables.forEach((name, value) -> list.add(new Variable(name, value)));
        var execution = StepExecution.create(step, "p-1", executions.size() + 1).toBuilder()
                .status(status)
                .startedAt(startedAt == null ? null : T0.plusSeconds(startedAt))
                .finishedAt(finishedAt == null ? null : T0.plusSeconds(finishedAt))
                .dispatchCount(startedAt == null ? 0 : 1)
                .variables(list)
                .build();
        executions.add(execution);
        return execution;
    }

    private void log(StepExecution execution, int at, String type, String message) {
        logs.add(new LogMessage(UUID.randomUUID().toString(), T0.plusSeconds(at), "p-1", execution.getId(), type, message,
                "system"));
    }

    private static Map<String, String> with(Map<String, String> base, String... more) {
        var map = new LinkedHashMap<>(base);
        for (int i = 0; i < more.length; i += 2) {
            map.put(more[i], more[i + 1]);
        }
        return map;
    }

    private ProcessScenario export(ProcessScenarioOptions options) {
        return ProcessScenarioBuilder.build(process, executions, logs, options, T0.plusDays(1));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> body, String key) {
        return (Map<String, Object>) body.get(key);
    }
}
