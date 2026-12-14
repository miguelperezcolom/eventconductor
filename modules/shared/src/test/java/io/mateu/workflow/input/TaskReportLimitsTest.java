package io.mateu.workflow.input;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaskReportLimitsTest {

    @Test
    void shortAndNullMessagesAreKeptAsTheyAre() {
        assertThat(TaskReportLimits.truncate(null)).isNull();
        assertThat(TaskReportLimits.truncate("hola")).isEqualTo("hola");
        var exact = "x".repeat(TaskReportLimits.MAX_LOG_MESSAGE_LENGTH);
        assertThat(TaskReportLimits.truncate(exact)).isSameAs(exact);
    }

    @Test
    void aLongMessageIsCutToTheLimitAndSaysSo() {
        var cut = TaskReportLimits.truncate("x".repeat(TaskReportLimits.MAX_LOG_MESSAGE_LENGTH + 100));

        assertThat(cut).hasSize(TaskReportLimits.MAX_LOG_MESSAGE_LENGTH).endsWith("… [truncated]");
    }

    @Test
    void aResourceIsANameAndAnAbsoluteHttpUrl() {
        assertThatCode(() -> TaskReportLimits.checkResource("invoice", "https://example.com/i/7")).doesNotThrowAnyException();
        assertThatCode(() -> TaskReportLimits.checkResource("log", "http://logs.local:8080/x?y=1")).doesNotThrowAnyException();
    }

    @Test
    void aResourceWithoutANameIsRejected() {
        assertThatThrownBy(() -> TaskReportLimits.checkResource(null, "https://example.com"))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("needs a name");
        assertThatThrownBy(() -> TaskReportLimits.checkResource("  ", "https://example.com"))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("needs a name");
    }

    @Test
    void urlsThatAreNotLinksTheConsoleCanRenderAreRejected() {
        assertThatThrownBy(() -> TaskReportLimits.checkUrl(null))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("needs a url");
        assertThatThrownBy(() -> TaskReportLimits.checkUrl(" "))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("needs a url");
        assertThatThrownBy(() -> TaskReportLimits.checkUrl("javascript:alert(1)"))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("not 'javascript'");
        assertThatThrownBy(() -> TaskReportLimits.checkUrl("/relative/path"))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("(relative)");
        assertThatThrownBy(() -> TaskReportLimits.checkUrl("https:///no-host"))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("name a host");
        assertThatThrownBy(() -> TaskReportLimits.checkUrl("http://exa mple.com"))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("not a valid URL");
        assertThatThrownBy(() -> TaskReportLimits.checkUrl("https://example.com/" + "a".repeat(TaskReportLimits.MAX_URL_LENGTH)))
                .isInstanceOf(InputLimits.InputRejectedException.class).hasMessageContaining("character limit");
    }
}
