package io.mateu.workflow.runner;

import io.mateu.workflow.test.WaitingTask;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConsolePrompterTest {

    @Test
    void anAnswerIsJsonOrKeyValuePairsWithTypedValues() {
        assertThat(ConsolePrompter.parse("", true)).isEqualTo(new Prompter.Complete(Map.of()));
        assertThat(ConsolePrompter.parse("{\"approved\": true}", true))
                .isEqualTo(new Prompter.Complete(Map.of("approved", true)));
        assertThat(ConsolePrompter.parse("approved=true nights=3 guest=Ann note=\"a b\" tags=[1,2]", true))
                .isEqualTo(new Prompter.Complete(Map.of("approved", true, "nights", 3, "guest", "Ann", "note", "a b",
                        "tags", List.of(1, 2))));
    }

    @Test
    void commandsFailWaitOrAbort() {
        assertThat(ConsolePrompter.parse(":fail DECLINED", true)).isEqualTo(new Prompter.Fail("DECLINED", true));
        assertThat(ConsolePrompter.parse(":fail DECLINED final", true)).isEqualTo(new Prompter.Fail("DECLINED", false));
        assertThat(ConsolePrompter.parse(":wait", false)).isEqualTo(new Prompter.Wait());
        assertThat(ConsolePrompter.parse(":abort", true)).isEqualTo(new Prompter.Abort());
    }

    @Test
    void whatIsNotAnAnswerSaysWhy() {
        assertThatThrownBy(() -> ConsolePrompter.parse(":fail", true)).hasMessageContaining("needs an error code");
        assertThatThrownBy(() -> ConsolePrompter.parse(":fail X", false)).hasMessageContaining("cannot fail");
        assertThatThrownBy(() -> ConsolePrompter.parse(":wait", true)).hasMessageContaining("time does not answer it");
        assertThatThrownBy(() -> ConsolePrompter.parse(":nope", true)).hasMessageContaining("unknown command");
        assertThatThrownBy(() -> ConsolePrompter.parse("novalue", true)).hasMessageContaining("is not key=value");
        assertThatThrownBy(() -> ConsolePrompter.parse("a=\"open", true)).hasMessageContaining("not closed");
        assertThatThrownBy(() -> ConsolePrompter.parse("{nope", true)).hasMessageContaining("not JSON");
    }

    @Test
    void aWrongAnswerIsAskedAgainAndWaitNeedsSomethingDue() {
        var out = new ByteArrayOutputStream();
        var print = new PrintStream(out, true, StandardCharsets.UTF_8);
        var task = new WaitingTask("p", "d", "approve", "complete-form", 1, Map.of("__internal", "x", "guest", "Ann"));

        var answer = ConsolePrompter.scripted(print, "oops", "ok=1").answerTask(task, "'Approve'", "approval-form");
        assertThat(answer).isEqualTo(new Prompter.Complete(Map.of("ok", 1)));
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("form 'approval-form'").contains("guest=Ann")
                .doesNotContain("__internal").contains("'oops' is not key=value");

        var message = ConsolePrompter.scripted(print, ":wait", "").answerMessage("'Pay'", "paid", "BK", null);
        assertThat(message).isEqualTo(new Prompter.Complete(Map.of()));
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("nothing falls due while it waits");

        assertThat(ConsolePrompter.scripted(print, ":wait").answerMessage("'Pay'", "paid", "BK", LocalDateTime.now()))
                .isEqualTo(new Prompter.Wait());
        assertThat(ConsolePrompter.scripted(print).answerTask(task, "'Approve'", null)).isNull();
    }
}
