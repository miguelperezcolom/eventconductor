package io.mateu.workflow.integration.connectors.console;

import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.MainFilter;

/** Filter of the Connectors page: every version, or only the latest of each connector. */
public record ConnectorFilters(@MainFilter @Label("All versions") Boolean allVersions) {
}
