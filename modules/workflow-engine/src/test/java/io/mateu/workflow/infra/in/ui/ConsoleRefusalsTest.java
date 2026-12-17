package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConsoleRefusalsTest {

    @Test
    void a_refusal_reaches_the_user_as_written() {
        var refusal = FlowAuthorizationDeniedException.of("view process 'p1'", "hana", List.of(), List.of("namespace:finance"));
        assertThatThrownBy(() -> ConsoleRefusals.shown(() -> { throw refusal; }))
                .isInstanceOf(UserFacingException.class)
                .hasMessage("Caller 'hana' may not view process 'p1': missing role(s) [namespace:finance]")
                .hasCause(refusal)
                .satisfies(e -> org.assertj.core.api.Assertions.assertThat(((UserFacingException) e).title()).isEqualTo("Not allowed"));
    }

    @Test
    void anything_else_is_left_alone() {
        assertThatCode(() -> ConsoleRefusals.shown(() -> { })).doesNotThrowAnyException();
        assertThatThrownBy(() -> ConsoleRefusals.shown(() -> { throw new IllegalStateException("bug"); }))
                .isInstanceOf(IllegalStateException.class);
    }
}
