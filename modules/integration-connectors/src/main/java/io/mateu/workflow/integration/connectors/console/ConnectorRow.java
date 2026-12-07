package io.mateu.workflow.integration.connectors.console;

import io.mateu.uidl.annotations.Details;
import io.mateu.uidl.interfaces.Identifiable;

/**
 * A row of the Connectors page: one connector version as the engine loaded it, and — opened under the
 * row — its operations, each with the {@code operation:} a step writes to use it.
 */
public record ConnectorRow(
        String id,          // the ref, <id>@<version>
        String title,
        String baseUrl,
        String auth,        // the auth types it accepts, comma separated
        int operations,
        String description,
        @Details
        String detail) implements Identifiable {
}
