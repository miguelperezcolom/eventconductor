package io.mateu.workflow.integration.polling;

import io.mateu.workflow.application.out.TriggerHealthProvider;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Optional;

/** How each polling trigger is doing, for the Events page, its REST and MCP listings. */
public class PollTriggerHealth implements TriggerHealthProvider {

    private static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'")
            .withZone(ZoneOffset.UTC);

    private final PollTriggers polls;

    public PollTriggerHealth(PollTriggers polls) {
        this.polls = polls;
    }

    @Override
    public Optional<TriggerHealth> health(String workflowId, String triggerId) {
        return polls.state(workflowId, triggerId).map(state -> new TriggerHealth(polls.failing(state), summary(state)));
    }

    static String summary(PollState state) {
        var text = new StringBuilder();
        if (state.lastOutcome() == null) {
            text.append("not polled yet");
        } else if (state.lastOutcome() == PollState.Outcome.OK) {
            text.append("last poll ").append(AT.format(state.lastRunAt())).append(" OK: ")
                    .append(state.lastFound() == null ? 0 : state.lastFound()).append(" found, ")
                    .append(state.lastStarted() == null ? 0 : state.lastStarted()).append(" started");
        } else {
            text.append("FAILING ").append(state.consecutiveFailures()).append("× (last ")
                    .append(AT.format(state.lastRunAt())).append("): ").append(state.lastError());
        }
        if (state.inFlight()) {
            text.append("; polling now");
        } else {
            text.append("; next ").append(AT.format(state.nextRunAt()));
        }
        return text.toString();
    }
}
