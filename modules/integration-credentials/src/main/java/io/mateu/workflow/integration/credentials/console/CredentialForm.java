package io.mateu.workflow.integration.credentials.console;

import io.mateu.uidl.annotations.EditableOnlyWhenCreating;
import io.mateu.uidl.annotations.FormLayout;
import io.mateu.uidl.annotations.Help;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.Stereotype;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.integration.credentials.Credential;
import io.mateu.workflow.integration.credentials.CredentialService;
import io.mateu.workflow.integration.credentials.CredentialType;
import jakarta.validation.constraints.NotNull;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Creating a credential, or changing one: what it is, where it may be sent, and its fields.
 *
 * <p>One form for every type: fill the fields your type uses (the help says which) and leave the rest empty.
 * Secrets go in and never come back — editing shows them empty, and a secret left empty keeps its value, so
 * typing one is rotating it; changing where it is sent (hosts, token URI) needs it typed again. An {@code oauth2-authorization-code} credential is the result of a person consenting:
 * creating one here leads to the provider's consent page, and it exists once the provider sends the browser back.
 */
@FormLayout(columns = 2)
public class CredentialForm {

    /** The types a credential can be created as here. */
    public enum Kind {
        basic, bearer, api_key, oauth2_client_credentials,
        /** No secret typed: creating it starts a consent at the provider (app), and the callback stores it. */
        oauth2_authorization_code;

        CredentialType type() {
            return CredentialType.of(name().replace('_', '-'));
        }

        static Kind of(CredentialType type) {
            return Arrays.stream(values()).filter(kind -> kind.type() == type).findFirst().orElse(null);
        }
    }

    @NotNull
    @EditableOnlyWhenCreating
    @Label("Name")
    @Help("How steps name it: auth: { credential: <name> }. Letters, digits, '.', '_' and '-'.")
    String name;

    @NotNull
    @EditableOnlyWhenCreating
    @Label("Type")
    Kind type;

    @Label("Description")
    String description;

    @NotNull
    @Label("Hosts")
    @Help("Where it may be sent, comma separated: api.example.com, *.example.com. A step calling any other host"
            + " fails instead of sending it. Changing them on a saved credential needs its secret typed again.")
    String hosts;

    @Label("Username")
    @Help("basic")
    String username;

    @Stereotype(FieldStereotype.password)
    @Label("Password")
    @Help("basic — a secret")
    String password;

    @Stereotype(FieldStereotype.password)
    @Label("Token")
    @Help("bearer — a secret")
    String token;

    @Label("Header")
    @Help("api-key: the header (or query parameter) that carries it, e.g. X-API-Key")
    String header;

    @Label("In")
    @Help("api-key: header (default) or query")
    String in;

    @Stereotype(FieldStereotype.password)
    @Label("Value")
    @Help("api-key — a secret")
    String value;

    @Label("App")
    @Help("oauth2-authorization-code: the OAuth2 app to consent to (OAuth2 apps page)")
    String app;

    @Label("Token URI")
    @Help("oauth2-client-credentials. Changing it on a saved credential needs the client id and secret typed again.")
    String tokenUri;

    @Label("Scope")
    @Help("oauth2-client-credentials, oauth2-authorization-code: space separated; empty for the app's")
    String scope;

    @Label("Client id")
    @Help("oauth2-client-credentials")
    String clientId;

    @Stereotype(FieldStereotype.password)
    @Label("Client secret")
    @Help("oauth2-client-credentials — a secret")
    String clientSecret;

    /** The form for changing {@code credential}: its settings, never its secrets. */
    static CredentialForm of(Credential credential) {
        var form = new CredentialForm();
        form.name = credential.name();
        form.type = Kind.of(credential.type());
        form.description = credential.description();
        form.hosts = String.join(", ", credential.hosts());
        var settings = credential.settings() == null ? Map.<String, String>of() : credential.settings();
        form.app = settings.get("app");
        form.header = settings.get("header");
        form.in = settings.get("in");
        form.tokenUri = settings.get("tokenUri");
        form.scope = settings.get("scope");
        return form;
    }

    CredentialService.NewCredential creation() {
        var kind = type == null ? null : type.type();
        return new CredentialService.NewCredential(name, kind == null ? null : kind.id(), description, hostList(),
                pick(kind == null ? List.of() : kind.settings()), pick(kind == null ? List.of() : kind.secrets()));
    }

    boolean isConsent() {
        return type == Kind.oauth2_authorization_code;
    }

    io.mateu.workflow.integration.credentials.OAuth2Service.AuthorizationRequest consent() {
        return new io.mateu.workflow.integration.credentials.OAuth2Service.AuthorizationRequest(name, app, description,
                hostList(), scope == null ? List.of() : Arrays.stream(scope.trim().split("\\s+"))
                        .filter(part -> !part.isEmpty()).toList());
    }

    CredentialService.CredentialChanges changes(CredentialType kind) {
        return new CredentialService.CredentialChanges(description, hostList(), pick(kind.settings()), typedSecrets(kind));
    }

    /** The secrets typed in this form: empty when none was, which leaves the stored ones alone. */
    Map<String, String> typedSecrets(CredentialType kind) {
        return pick(kind.secrets());
    }

    private List<String> hostList() {
        return hosts == null ? List.of() : Arrays.stream(hosts.split("[,\\s]+")).map(String::trim)
                .filter(host -> !host.isEmpty()).toList();
    }

    private Map<String, String> pick(List<String> fields) {
        var all = new LinkedHashMap<String, String>();
        all.put("username", username);
        all.put("password", password);
        all.put("token", token);
        all.put("app", app);
        all.put("header", header);
        all.put("in", in);
        all.put("value", value);
        all.put("tokenUri", tokenUri);
        all.put("scope", scope);
        all.put("clientId", clientId);
        all.put("clientSecret", clientSecret);
        var picked = new LinkedHashMap<String, String>();
        for (var field : fields) {
            var v = all.get(field);
            if (v != null && !v.isBlank()) picked.put(field, v);
        }
        return picked;
    }

    @Override
    public String toString() {
        return name == null ? "New credential" : "Credential " + name;
    }
}
