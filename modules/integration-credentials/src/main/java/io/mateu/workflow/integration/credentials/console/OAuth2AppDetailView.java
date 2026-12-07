package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.annotations.Action;
import io.mateu.uidl.annotations.Colspan;
import io.mateu.uidl.annotations.Hidden;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.Toolbar;
import io.mateu.uidl.data.Element;
import io.mateu.uidl.data.UICommand;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.uidl.interfaces.VisibilitySupplier;
import io.mateu.workflow.integration.credentials.OAuth2App;
import io.mateu.workflow.integration.credentials.OAuth2Service;
import io.mateu.workflow.security.CallerResolver;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Map;
import java.util.stream.Collectors;

/** An OAuth2 app's page: how it is configured, the credentials people granted through it, and its audit. */
public class OAuth2AppDetailView implements VisibilitySupplier {

    final OAuth2Service oauth2;
    final ObjectProvider<CallerResolver> callerResolver;

    @Hidden
    String id;

    @Hidden
    boolean stored;

    @Label("Description")
    String description;

    @Label("Source")
    String source;

    @Label("Authorization URI")
    String authorizationUri;

    @Label("Token URI")
    String tokenUri;

    @Label("Scopes")
    String scopes;

    @Label("PKCE")
    String pkce;

    @Label("Hosts")
    String hosts;

    @Label("Credentials")
    String credentials;

    @Label("")
    @Colspan(2)
    Element audit;

    public OAuth2AppDetailView(OAuth2Service oauth2, ObjectProvider<CallerResolver> callerResolver) {
        this.oauth2 = oauth2;
        this.callerResolver = callerResolver;
    }

    public OAuth2AppDetailView load(String name) {
        OAuth2App app = oauth2.getApp(name);
        id = app.name();
        stored = OAuth2App.STORE.equals(app.source());
        description = app.description() == null ? "—" : app.description();
        source = stored ? "Created here (store)" : "Configuration (workflow.credentials.oauth2.apps) — change it there";
        authorizationUri = app.authorizationUri();
        tokenUri = app.tokenUri();
        scopes = app.scopes().isEmpty() ? "—" : String.join(" ", app.scopes());
        pkce = app.pkce() ? "yes" : "no";
        hosts = CredentialFormats.list(app.hosts());
        var granted = oauth2.credentialsOf(app.name());
        credentials = granted.isEmpty()
                ? "— (create one on the Credentials page: type oauth2_authorization_code, app " + app.name() + ")"
                : String.join(", ", granted);
        var entries = oauth2.appAudit(app.name(), 50);
        audit = Element.builder()
                .attributes(Map.of())
                .on(Map.of())
                .name("div")
                .html(true)
                .content("<h4>Audit</h4>" + (entries.isEmpty() ? "<p>—</p>" : entries.stream()
                        .map(entry -> "<li>" + CredentialFormats.escape(CredentialFormats.when(entry.at()) + " — "
                                + entry.action() + (entry.actor() == null ? "" : " by " + entry.actor())) + "</li>")
                        .collect(Collectors.joining("", "<ul>", "</ul>"))))
                .style("width: 100%;")
                .build();
        return this;
    }

    @Toolbar
    @Label("Delete")
    @Action(confirmationRequired = true, confirmationTitle = "Delete OAuth2 app",
            confirmationMessage = "Delete this app and its client secret?",
            confirmationText = "Delete", confirmationDenialText = "Cancel")
    public UICommand deleteApp(HttpRequest httpRequest) {
        oauth2.deleteApp(id, caller());
        return UICommand.navigateTo("../oauth2Apps");
    }

    @Override
    public boolean isHidden(String memberName, HttpRequest httpRequest) {
        return switch (memberName) {
            case "new", "delete", "edit" -> true;
            case "deleteApp" -> !stored;
            default -> false;
        };
    }

    private String caller() {
        var resolver = callerResolver == null ? null : callerResolver.getIfAvailable();
        var context = resolver == null ? null : resolver.current();
        return context == null ? null : context.subject();
    }

    @Override
    public String toString() {
        return id != null ? "OAuth2 app " + id : "OAuth2 app";
    }
}
