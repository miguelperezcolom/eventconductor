package io.mateu.workflow.integration.polling.console;

import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.MainFilter;

/** Filter of the Polling page: only the triggers whose polls are failing. */
public record PollFilters(@MainFilter @Label("Only failing") Boolean onlyFailing) {
}
