package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.data.Status;
import io.mateu.uidl.interfaces.Identifiable;

/** A row of the Credentials page. Never a secret: only what the engine says about a credential. */
public record CredentialRow(
        String id,           // the credential's name
        String type,
        Status status,
        String hosts,
        int usedBy,          // definitions whose steps name it
        String lastUsed,
        String description) implements Identifiable {
}
