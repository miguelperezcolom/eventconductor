package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TransformRulesTest {

    @Test
    void aTransformThatSetsAndUnsetsIsValid() {
        assertThat(TransformRules.violations("shape", "TRANSFORM",
                Map.of("total", "${sum(items, i -> i.price)}", "title", "Order ${id}"), List.of("raw"), false)).isEmpty();
        assertThat(TransformRules.violations("shape", "TRANSFORM", null, List.of("raw"), false)).isEmpty();
    }

    @Test
    void aTransformMustDoSomething() {
        assertThat(TransformRules.violations("shape", "TRANSFORM", null, null, false))
                .singleElement().asString().contains("must set or unset at least one variable");
        assertThat(TransformRules.violations("shape", "TRANSFORM", Map.of(), List.of(), false))
                .singleElement().asString().contains("must set or unset");
    }

    @Test
    void namesMustBeReadableByLaterTemplates() {
        var violations = TransformRules.violations("shape", "TRANSFORM",
                Map.of("1st", "x", "__task", "x", "businessKey", "x", "with space", "x"), List.of("now"), false);
        assertThat(violations).anyMatch(v -> v.contains("'1st' is not a variable name"));
        assertThat(violations).anyMatch(v -> v.contains("'__task' starts with __"));
        assertThat(violations).anyMatch(v -> v.contains("'businessKey' is a name every template already reads"));
        assertThat(violations).anyMatch(v -> v.contains("'with space' is not a variable name"));
        assertThat(violations).anyMatch(v -> v.contains("unset: 'now' is a name"));
    }

    @Test
    void shapesAndConflicts() {
        assertThat(TransformRules.violations("shape", "TRANSFORM", "total: 1", null, false))
                .anyMatch(v -> v.contains("set is a map"));
        assertThat(TransformRules.violations("shape", "TRANSFORM", null, "raw", false))
                .anyMatch(v -> v.contains("unset is a list"));
        assertThat(TransformRules.violations("shape", "TRANSFORM", Map.of("raw", "x"), List.of("raw"), false))
                .anyMatch(v -> v.contains("raw is both in set and in unset"));
        var nullValue = new java.util.HashMap<String, Object>();
        nullValue.put("total", null);
        assertThat(TransformRules.violations("shape", "TRANSFORM", nullValue, null, false))
                .anyMatch(v -> v.contains("set.total has no value"));
        assertThat(TransformRules.violations("shape", "TRANSFORM", Map.of("a", "x"), null, true))
                .anyMatch(v -> v.contains("cannot declare forEach"));
    }

    @Test
    void setAndUnsetBelongToTransformOnly() {
        assertThat(TransformRules.violations("notify", "ACTION", Map.of("a", "x"), List.of("b"), false))
                .containsExactly("Step 'notify': set applies only to TRANSFORM steps",
                        "Step 'notify': unset applies only to TRANSFORM steps");
        assertThat(TransformRules.violations("notify", "ACTION", null, null, false)).isEmpty();
    }
}
