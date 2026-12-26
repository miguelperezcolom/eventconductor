package io.mateu.workflow.test;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * guides/rule-evaluation: "a RULE step writes each output as a process variable — text as is, a number in plain
 * notation, a map or a list as JSON". Embedded mode (worker-embedded + rule-runtime).
 */
@EventConductorTest(classes = WorkflowTestApplication.class, definitions = "src/test/rule-flows/embedded-pass-on.json",
        properties = "rules.source=classpath")
class RuleStepEmbeddedStructuredOutputTest {

    @Test
    void controlATextIsPassedOnAsItWas(WorkflowTestRuntime runtime) {
        assertThat(runtime.start("embedded-pass-on", "pass-on-1", Map.of("order", "A-1", "remark", "fragile")))
                .isCompleted().hasVariable("kept", "A-1").hasVariable("note", "fragile");
    }

    @Test
    void aMapIsWrittenAsJson(WorkflowTestRuntime runtime) {
        assertThat(runtime.start("embedded-pass-on", "pass-on-2", Map.of("order", "{\"sku\":\"A-1\",\"qty\":2}", "remark", "x")))
                .isCompleted().hasVariable("kept", "{\"sku\":\"A-1\",\"qty\":2}");
    }

    @Test
    void aListIsWrittenAsJson(WorkflowTestRuntime runtime) {
        assertThat(runtime.start("embedded-pass-on", "pass-on-3", Map.of("order", "[\"A-1\",\"B-2\"]", "remark", "x")))
                .isCompleted().hasVariable("kept", "[\"A-1\",\"B-2\"]");
    }
}
