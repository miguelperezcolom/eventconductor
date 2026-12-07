package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.annotations.Colspan;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.data.Element;
import io.mateu.workflow.integration.credentials.OAuth2Service;

import java.util.Map;

/**
 * What creating an {@code oauth2-authorization-code} credential lands on: the link to the provider's consent page.
 * The credential appears in the list once the provider has sent the browser back to the engine.
 */
public class ConsentView {

    @Label("")
    @Colspan(2)
    Element consent;

    String credential;

    static ConsentView of(OAuth2Service.AuthorizationStart start) {
        var view = new ConsentView();
        view.credential = start.credential();
        view.consent = Element.builder()
                .attributes(Map.of())
                .on(Map.of())
                .name("div")
                .html(true)
                .content("<p>Credential <b>" + CredentialFormats.escape(start.credential()) + "</b> is created when you"
                        + " consent at the provider (app " + CredentialFormats.escape(start.app()) + "). The link"
                        + " expires at " + CredentialFormats.escape(CredentialFormats.when(start.expiresAt())) + ".</p>"
                        + "<p><a id=\"ec-consent-link\" href=\"" + CredentialFormats.escape(start.authorizationUrl())
                        + "\" rel=\"noopener noreferrer\">Continue to the provider</a></p>")
                .style("width: 100%;")
                .build();
        return view;
    }

    static ConsentView expired(String credential) {
        var view = new ConsentView();
        view.credential = credential;
        view.consent = Element.builder()
                .attributes(Map.of())
                .on(Map.of())
                .name("div")
                .html(true)
                .content("<p>No credential named <b>" + CredentialFormats.escape(credential) + "</b>, and no consent"
                        + " pending for it here. If you were creating it, start again: the consent flow expired, or was"
                        + " started on another instance.</p>")
                .style("width: 100%;")
                .build();
        return view;
    }

    @Override
    public String toString() {
        return "Authorise " + credential;
    }
}
