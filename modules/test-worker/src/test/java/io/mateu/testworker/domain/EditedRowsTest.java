package io.mateu.testworker.domain;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The override's variables and log lines are typed in the grid's own rows, so a row may be left empty. */
class EditedRowsTest {

    @Test
    void emptyVariableRowsAreLeftOutAndTheRestKeepTheirOrder() {
        assertThat(EditedRows.variables(Arrays.asList(new Variable("b", "1"), new Variable(null, null), null,
                new Variable(" ", ""), new Variable("a", null))))
                .containsExactly(new Variable("b", "1"), new Variable("a", null));
        assertThat(EditedRows.variables(null)).isEmpty();
    }

    @Test
    void emptyLogRowsAreLeftOutAndALineWithNoTypeIsInfo() {
        assertThat(EditedRows.logs(Arrays.asList(new LogLine(null, " ", null), null,
                new LogLine(null, "checking", 10L), new LogLine(MessageType.Error, "low", null))))
                .containsExactly(new LogLine(MessageType.Info, "checking", 10L),
                        new LogLine(MessageType.Error, "low", null));
        assertThat(EditedRows.logs(null)).isEmpty();
    }

    @Test
    void anOverrideKeepsNoEmptyRow() {
        var override = override(Arrays.asList(new Variable("", ""), new Variable("x", "1")),
                Arrays.asList(new LogLine(null, null, null), new LogLine(MessageType.Info, "hi", null)));
        assertThat(override.variables()).containsExactly(new Variable("x", "1"));
        assertThat(override.logs()).containsExactly(new LogLine(MessageType.Info, "hi", null));
        assertThatCode(override::checkRows).doesNotThrowAnyException();
    }

    @Test
    void aValueWithNoNameIsRefusedOnSave() {
        var override = override(List.of(new Variable("", "BK-1")), List.of());
        assertThatThrownBy(override::checkRows)
                .isInstanceOf(UserFacingException.class)
                .hasMessageContaining("no name");
    }

    @Test
    void aLogLineWithNoMessageIsRefusedOnSave() {
        var override = override(List.of(), List.of(new LogLine(MessageType.Error, "", 50L)));
        assertThatThrownBy(override::checkRows)
                .isInstanceOf(UserFacingException.class)
                .hasMessageContaining("no message");
    }

    private static TaskOverride override(List<Variable> variables, List<LogLine> logs) {
        return new TaskOverride(null, "rule", null, "charge-card", null, true, null, null, null,
                null, null, false, variables, logs);
    }
}
