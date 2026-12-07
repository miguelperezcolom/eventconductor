package io.mateu.workflow.integration.polling.console;

import io.mateu.uidl.data.StatusType;
import io.mateu.workflow.integration.polling.PollState;
import io.mateu.workflow.integration.polling.PollTriggers;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PollingTriggersTest {

    private final PollTriggers polls = mock(PollTriggers.class);
    private final PollingTriggers page = new PollingTriggers(polls);

    private static PollState state(PollState.Outcome outcome, int failures, String runId, String error) {
        return new PollState("orders", "new-orders", "c-42", true, Instant.parse("2026-12-07T10:05:00Z"),
                outcome == null ? null : Instant.parse("2026-12-07T10:00:00Z"), outcome, error, 3, 1, failures, runId,
                null, null);
    }

    @Test
    void aRowSaysHowTheLastPollWent() {
        var ok = state(PollState.Outcome.OK, 0, null, null);
        var failing = state(PollState.Outcome.FAILED, 5, null, "HTTP 503");
        when(polls.failing(ok)).thenReturn(false);
        when(polls.failing(failing)).thenReturn(true);

        var okRow = page.toRow(ok);
        assertThat(okRow.id()).isEqualTo("orders/new-orders");
        assertThat(okRow.status().type()).isEqualTo(StatusType.SUCCESS);
        assertThat(okRow.lastResult()).isEqualTo("3 found, 1 new");
        assertThat(okRow.detail()).isEqualTo("Cursor: c-42");

        var failingRow = page.toRow(failing);
        assertThat(failingRow.status().type()).isEqualTo(StatusType.DANGER);
        assertThat(failingRow.lastResult()).isEqualTo("failed (5 in a row)");
        assertThat(failingRow.detail()).contains("Last error: HTTP 503");

        assertThat(page.toRow(state(null, 0, null, null)).status().message()).isEqualTo("Not polled yet");
        assertThat(page.toRow(state(PollState.Outcome.OK, 0, "run-1", null)).status().message()).isEqualTo("Polling");
    }

    @Test
    void runNowMakesTheSelectedTriggersDue() {
        var ok = state(PollState.Outcome.OK, 0, null, null);
        when(polls.states()).thenReturn(List.of(ok));

        page.runNowSelected(page.rows());

        verify(polls).runNow("orders", "new-orders");
    }
}
