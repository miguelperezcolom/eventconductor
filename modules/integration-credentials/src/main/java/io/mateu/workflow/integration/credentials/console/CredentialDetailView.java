package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.annotations.Action;
import io.mateu.uidl.annotations.Colspan;
import io.mateu.uidl.annotations.Hidden;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.Toolbar;
import io.mateu.uidl.data.Element;
import io.mateu.uidl.data.Status;
import io.mateu.uidl.data.UICommand;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.uidl.interfaces.VisibilitySupplier;
import io.mateu.workflow.integration.credentials.Credential;
import io.mateu.workflow.integration.credentials.CredentialService;
import io.mateu.workflow.integration.credentials.CredentialStatus;
import io.mateu.workflow.integration.credentials.CredentialType;
import io.mateu.workflow.integration.credentials.OAuth2Service;
import io.mateu.workflow.security.CallerResolver;
import org.springframework.beans.factory.ObjectProvider;

import java.net.URI;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A credential's page: what it is, where it may go, who uses it, and its audit trail — never a secret.
 * Disable, enable, delete; re-authorise when it is an OAuth2 consent.
 */
public class CredentialDetailView implements VisibilitySupplier {

    final CredentialService credentials;
    final ObjectProvider<OAuth2Service> oauth2;
    final ObjectProvider<CallerResolver> callerResolver;

    @Hidden
    String id;

    @Hidden
    CredentialStatus state;

    @Hidden
    CredentialType kind;

    /** Promoted to a header badge. */
    Status status;

    @Label("Type")
    String type;

    @Label("Description")
    String description;

    @Label("Hosts")
    String hosts;

    @Label("Settings")
    String settings;

    @Label("Status reason")
    String statusReason;

    @Label("Used by")
    String usedBy;

    @Label("Last used")
    String lastUsed;

    @Label("Created")
    String created;

    @Label("Updated")
    String updated;

    @Label("")
    @Colspan(2)
    Element audit;

    public CredentialDetailView(CredentialService credentials, ObjectProvider<OAuth2Service> oauth2,
                                ObjectProvider<CallerResolver> callerResolver) {
        this.credentials = credentials;
        this.oauth2 = oauth2;
        this.callerResolver = callerResolver;
    }

    public CredentialDetailView load(String name) {
        return fill(credentials.get(name));
    }

    CredentialDetailView fill(Credential credential) {
        id = credential.name();
        state = credential.status();
        kind = credential.type();
        status = CredentialFormats.status(credential.status());
        type = credential.type().id();
        description = credential.description() == null ? "—" : credential.description();
        hosts = CredentialFormats.list(credential.hosts());
        var known = credential.settings() == null ? Map.<String, String>of() : credential.settings();
        settings = known.isEmpty() ? "—" : known.entrySet().stream()
                .map(e -> e.getKey() + ": " + e.getValue()).collect(Collectors.joining(", "));
        statusReason = credential.statusReason() == null ? "—" : credential.statusReason();
        usedBy = CredentialFormats.list(credentials.usedBy(credential.name()));
        lastUsed = CredentialFormats.when(credential.lastUsedAt());
        created = CredentialFormats.when(credential.createdAt())
                + (credential.createdBy() == null ? "" : " by " + credential.createdBy());
        updated = CredentialFormats.when(credential.updatedAt())
                + (credential.updatedBy() == null ? "" : " by " + credential.updatedBy());
        var entries = credentials.audit(credential.name(), 50);
        audit = Element.builder()
                .attributes(Map.of())
                .on(Map.of())
                .name("div")
                .html(true)
                .content("<h4>Audit</h4>" + (entries.isEmpty() ? "<p>—</p>" : entries.stream()
                        .map(entry -> "<li>" + CredentialFormats.escape(CredentialFormats.when(entry.at()) + " — "
                                + entry.action() + (entry.actor() == null ? "" : " by " + entry.actor())
                                + (entry.detail() == null ? "" : " (" + entry.detail() + ")")) + "</li>")
                        .collect(Collectors.joining("", "<ul>", "</ul>"))))
                .style("width: 100%;")
                .build();
        return this;
    }

    @Toolbar(order = 10)
    @Label("Disable")
    @Action(confirmationRequired = true, confirmationTitle = "Disable credential",
            confirmationMessage = "Steps that use it will fail, without retrying, until it is enabled again.",
            confirmationText = "Disable", confirmationDenialText = "Cancel")
    public UICommand disable(HttpRequest httpRequest) {
        credentials.disable(id, "disabled from the console", caller());
        return reload();
    }

    @Toolbar(order = 20)
    @Label("Enable")
    public UICommand enable(HttpRequest httpRequest) {
        credentials.enable(id, caller());
        return reload();
    }

    /** Opens the provider's consent page; the provider sends the browser back to the engine's callback. */
    @Toolbar(order = 30)
    @Label("Re-authorise")
    public URI reauthorise(HttpRequest httpRequest) {
        var start = oauth2.getObject().reauthorize(id, null, caller(),
                CredentialFormats.callbackFromCurrentRequest(OAuth2Service.CALLBACK_PATH));
        return URI.create(start.authorizationUrl());
    }

    @Toolbar(order = 40)
    @Label("Delete")
    @Action(confirmationRequired = true, confirmationTitle = "Delete credential",
            confirmationMessage = "Delete this credential and its secrets? Steps that name it will fail.",
            confirmationText = "Delete", confirmationDenialText = "Cancel")
    public UICommand deleteCredential(HttpRequest httpRequest) {
        credentials.delete(id, caller());
        return UICommand.navigateTo("../credentials");
    }

    @Override
    public boolean isHidden(String memberName, HttpRequest httpRequest) {
        return switch (memberName) {
            case "new", "delete" -> true;
            case "edit" -> kind == CredentialType.OAUTH2_AUTHORIZATION_CODE;
            case "disable" -> state == CredentialStatus.DISABLED;
            case "enable" -> state != CredentialStatus.DISABLED;
            case "reauthorise" -> kind != CredentialType.OAUTH2_AUTHORIZATION_CODE || oauth2.getIfAvailable() == null;
            default -> false;
        };
    }

    private UICommand reload() {
        // names are letters, digits, '.', '_' and '-': a path segment as they are
        return UICommand.navigateTo(id);
    }

    private String caller() {
        var resolver = callerResolver == null ? null : callerResolver.getIfAvailable();
        var context = resolver == null ? null : resolver.current();
        return context == null ? null : context.subject();
    }

    @Override
    public String toString() {
        return id != null ? "Credential " + id : "Credential";
    }
}
