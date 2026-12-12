package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class IoMappingRulesTest {

    @Test
    void mappingsOnTheStepsThatTakeThemAreValid() {
        for (var type : List.of("ACTION", "USER_TASK", "RULE", "PROCESS")) {
            assertThat(IoMappingRules.violations("s", type, Map.of("amount", "${booking.total}", "currency", "EUR"),
                    Map.of("chargeId", "id", "total", "result.amount * 2"), null)).isEmpty();
        }
        assertThat(IoMappingRules.violations("s", "ACTION", null, null, List.of("x"))).isEmpty();
    }

    @Test
    void otherStepsPointAtTheirOwnBlock() {
        assertThat(IoMappingRules.violations("s", "HTTP_CALL", Map.of("a", "b"), null, null))
                .singleElement().asString().contains("http.input / http.output");
        assertThat(IoMappingRules.violations("s", "AGENT", null, Map.of("a", "b"), null))
                .singleElement().asString().contains("agent.input and agent.outputVariable");
        assertThat(IoMappingRules.violations("s", "LLM_CALL", null, Map.of("a", "b"), null))
                .singleElement().asString().contains("llm.output");
        assertThat(IoMappingRules.violations("s", "TIMER", Map.of("a", "b"), null, null))
                .singleElement().asString().contains("apply to ACTION, USER_TASK, RULE and PROCESS");
    }

    @Test
    void namesMustBeVariableNamesTheStepCanReceive() {
        var violations = IoMappingRules.violations("s", "USER_TASK",
                Map.of("1st", "x", "__task", "x", "businessKey", "x", "formId", "x"), Map.of("now", "x"), null);
        assertThat(violations).anyMatch(v -> v.contains("'1st' is not a variable name"));
        assertThat(violations).anyMatch(v -> v.contains("'__task' starts with __"));
        assertThat(violations).anyMatch(v -> v.contains("'businessKey' is a name every template already reads"));
        assertThat(violations).anyMatch(v -> v.contains("'formId' is added to the task by the engine"));
        assertThat(violations).anyMatch(v -> v.contains("output: 'now' is a name"));
        assertThat(IoMappingRules.violations("s", "RULE", Map.of("ruleId", "x"), null, null))
                .singleElement().asString().contains("'ruleId' is added to the task");
    }

    @Test
    void shapesAndConflicts() {
        assertThat(IoMappingRules.violations("s", "ACTION", "amount: 1", null, null))
                .singleElement().asString().contains("input is a map");
        assertThat(IoMappingRules.violations("s", "ACTION", null, List.of("x"), null))
                .singleElement().asString().contains("output is a map");
        assertThat(IoMappingRules.violations("s", "ACTION", null, Map.of(), null))
                .singleElement().asString().contains("output maps nothing");
        var nullValue = new java.util.HashMap<String, Object>();
        nullValue.put("a", null);
        assertThat(IoMappingRules.violations("s", "ACTION", nullValue, null, null))
                .singleElement().asString().contains("input.a has no value");
        assertThat(IoMappingRules.violations("s", "ACTION", null, Map.of("a", "  "), null))
                .singleElement().asString().contains("output.a must be an expression");
        assertThat(IoMappingRules.violations("s", "ACTION", null, Map.of("a", "${id}"), null))
                .singleElement().asString().contains("is an expression, not a template: write \"id\"");
        assertThat(IoMappingRules.violations("s", "PROCESS", null, Map.of("a", "id"), List.of("b")))
                .singleElement().asString().contains("output and outputVariables");
    }

    @Test
    void anInputThatReadsASensitiveVariableMustKeepASensitiveName() {
        var sensitive = SensitiveVariableRules.matcher(List.of("card", "patient.*"));
        assertThat(IoMappingRules.sensitiveViolations("pay", Map.of("pan", "${card}"), sensitive))
                .singleElement().asString().contains("input.pan reads the sensitive variable(s) card");
        assertThat(IoMappingRules.sensitiveViolations("pay", Map.of("payload", Map.of("ssn", "${patient.ssn}")), sensitive))
                .singleElement().asString().contains("patient");
        assertThat(IoMappingRules.sensitiveViolations("pay", Map.of("card", "${card}", "amount", "${total}"), sensitive))
                .isEmpty();
        assertThat(IoMappingRules.sensitiveViolations("pay", Map.of("pan", "card"), sensitive)).isEmpty();
    }

    @Test
    void sensitiveOutputsCoverTheOutputKeys() {
        assertThat(SensitiveVariableRules.stepViolations(true, null, List.of("token"), "step 'x'")).isEmpty();
        assertThat(SensitiveVariableRules.stepViolations(true, null, null, "step 'x'"))
                .singleElement().asString().contains("no outputVariables (or output)");
        assertThat(SensitiveVariableRules.patternsOf(Map.of("steps", List.of(
                Map.of("id", "t", "sensitiveOutputs", true, "output", Map.of("token", "id"))))))
                .containsExactly("token");
    }
}
