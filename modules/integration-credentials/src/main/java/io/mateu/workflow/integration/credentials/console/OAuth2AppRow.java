package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.interfaces.Identifiable;

/** A row of the OAuth2 apps page. The client secret is never shown. */
public record OAuth2AppRow(String id, String description, String source, String hosts, String scopes,
                           int credentials) implements Identifiable {
}
