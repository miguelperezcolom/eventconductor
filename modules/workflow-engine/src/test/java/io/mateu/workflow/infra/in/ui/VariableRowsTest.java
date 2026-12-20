package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.domain.aggregates.Variable;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VariableRowsTest {

    @Test
    void emptyRowsAreLeftOutAndTheRestKeepTheirOrder() {
        assertThat(VariableRows.listed(Arrays.asList(new Variable("b", "1"), new Variable(null, null), null,
                new Variable(" ", ""), new Variable("a", null))))
                .containsExactly(new Variable("b", "1"), new Variable("a", null));
        assertThat(VariableRows.listed(null)).isEmpty();
    }

    @Test
    void aValueWithNoNameIsToldToTheUser() {
        assertThatThrownBy(() -> VariableRows.listed(List.of(new Variable("", "BK-1"))))
                .isInstanceOf(UserFacingException.class)
                .hasMessageContaining("no name");
    }
}
