package io.mateu.workflow.dtos;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ReservedVariablesTest {

    @Test
    void everyNameStartingWithTwoUnderscoresIsTheEngines() {
        assertThat(ReservedVariables.isReserved("__task")).isTrue();
        assertThat(ReservedVariables.isReserved("__group.g.startedAt")).isTrue();
        assertThat(ReservedVariables.isReserved("__")).isTrue();
        assertThat(ReservedVariables.isReserved("_task")).isFalse();
        assertThat(ReservedVariables.isReserved("task__")).isFalse();
        assertThat(ReservedVariables.isReserved("formId")).as("a process may hold a formId of its own").isFalse();
        assertThat(ReservedVariables.isReserved(null)).isFalse();
    }

    /** The engine adds its own after the process's: the last of a name is the one it meant. */
    @Test
    void theEnginesValueIsTheLastOfItsName() {
        var variables = Arrays.asList(new Variable("formId", "from-the-data"), null, new Variable("amount", "5"),
                new Variable("formId", "from-the-engine"));

        assertThat(ReservedVariables.engineValue(variables, "formId")).isEqualTo("from-the-engine");
        assertThat(ReservedVariables.engineValue(variables, "ruleId")).isNull();
        assertThat(ReservedVariables.engineValue(null, "formId")).isNull();
        assertThat(ReservedVariables.engineValue(List.of(), null)).isNull();
    }
}
