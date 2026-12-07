package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.MainFilter;
import io.mateu.workflow.integration.credentials.CredentialStatus;

/** Filters of the Credentials page. */
public record CredentialFilters(@MainFilter @Label("Status") CredentialStatus status) {
}
