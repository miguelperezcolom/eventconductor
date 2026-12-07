package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.annotations.FormLayout;
import io.mateu.uidl.annotations.Help;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.Stereotype;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.integration.credentials.OAuth2Service;
import jakarta.validation.constraints.NotNull;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Registering an OAuth2 app — the client this engine is at a provider — so people can consent to it. */
@FormLayout(columns = 2)
public class OAuth2AppForm {

    @NotNull
    @Label("Name")
    @Help("How credentials name it: letters, digits, '.', '_' and '-'.")
    String name;

    @Label("Description")
    String description;

    @NotNull
    @Label("Authorization URI")
    @Help("The provider's consent page, e.g. https://accounts.google.com/o/oauth2/v2/auth")
    String authorizationUri;

    @NotNull
    @Label("Token URI")
    @Help("e.g. https://oauth2.googleapis.com/token")
    String tokenUri;

    @Label("Scopes")
    @Help("Space separated: what a consent asks for unless the credential asks for others.")
    String scopes;

    @NotNull
    @Label("Hosts")
    @Help("Where its credentials may be sent, comma separated: gmail.googleapis.com, *.googleapis.com")
    String hosts;

    @Label("PKCE")
    @Help("On unless the provider rejects it. A client without a secret (a public client) must use it.")
    boolean pkce = true;

    @NotNull
    @Label("Client id")
    String clientId;

    @Stereotype(FieldStereotype.password)
    @Label("Client secret")
    @Help("Sealed with the credential key; never shown again.")
    String clientSecret;

    OAuth2Service.NewApp creation() {
        return new OAuth2Service.NewApp(name, description, authorizationUri, tokenUri, split(scopes, "\\s+"), pkce,
                null, Map.of(), split(hosts, "[,\\s]+"), clientId,
                clientSecret == null || clientSecret.isBlank() ? null : clientSecret);
    }

    private static List<String> split(String text, String separator) {
        return text == null ? List.of() : Arrays.stream(text.split(separator)).map(String::trim)
                .filter(part -> !part.isEmpty()).toList();
    }

    @Override
    public String toString() {
        return "New OAuth2 app";
    }
}
