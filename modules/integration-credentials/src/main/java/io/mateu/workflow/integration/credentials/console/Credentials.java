package io.mateu.workflow.integration.credentials.console;

import io.mateu.core.infra.declarative.orchestrators.crud.Crud;
import io.mateu.uidl.StyleConstants;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.ListToolbarButton;
import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.data.Page;
import io.mateu.uidl.data.SearchRequest;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.integration.credentials.Credential;
import io.mateu.workflow.integration.credentials.CredentialService;
import io.mateu.workflow.integration.credentials.CredentialStatus;
import io.mateu.workflow.security.CallerResolver;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

/**
 * The Credentials page (Integrations menu): the stored credentials steps name with
 * {@code auth: { credential: <name> }}, their status — a {@code NEEDS_REAUTH} is a person's job — and who
 * uses them. Create, change (typing a secret rotates it), disable, enable, delete, re-authorise.
 *
 * <p>Same service, audit and rules as {@code /workflow/api/credentials}: the page is one more caller of
 * {@link CredentialService}, with the console's caller as the actor.
 */
public class Credentials extends Crud<Object, CredentialForm, CredentialForm, CredentialFilters, CredentialRow, String> {

    final CredentialService credentials;
    final ObjectProvider<CredentialDetailView> detailView;
    final ObjectProvider<CallerResolver> callerResolver;
    final ObjectProvider<io.mateu.workflow.integration.credentials.OAuth2Service> oauth2;
    final PendingConsents pendingConsents;

    public Credentials(CredentialService credentials, ObjectProvider<CredentialDetailView> detailView,
                       ObjectProvider<CallerResolver> callerResolver,
                       ObjectProvider<io.mateu.workflow.integration.credentials.OAuth2Service> oauth2,
                       PendingConsents pendingConsents) {
        this.credentials = credentials;
        this.detailView = detailView;
        this.callerResolver = callerResolver;
        this.oauth2 = oauth2;
        this.pendingConsents = pendingConsents;
    }

    @Override
    public String title() {
        return "Credentials";
    }

    @Override
    public Class<CredentialFilters> filtersClass() {
        return CredentialFilters.class;
    }

    @Override
    public Class<CredentialRow> rowClass() {
        return CredentialRow.class;
    }

    @Override
    public ListingData<CredentialRow> search(SearchRequest searchRequest, HttpRequest httpRequest) {
        var filters = searchRequest.filters() instanceof CredentialFilters f ? f : null;
        var needle = searchRequest.searchText() == null ? "" : searchRequest.searchText().trim().toLowerCase();
        var all = credentials.list().stream()
                .filter(c -> filters == null || filters.status() == null || filters.status() == c.status())
                .filter(c -> needle.isEmpty() || c.name().toLowerCase().contains(needle)
                        || (c.description() != null && c.description().toLowerCase().contains(needle))
                        || c.hosts().stream().anyMatch(h -> h.toLowerCase().contains(needle)))
                .map(this::toRow)
                .toList();
        var pageable = searchRequest.pageable();
        int size = pageable.size() > 0 ? pageable.size() : Math.max(1, all.size());
        int lastPage = Math.max(0, (all.size() - 1) / size);
        int pageNumber = Math.min(Math.max(pageable.page(), 0), lastPage);
        var content = all.stream().skip((long) pageNumber * size).limit(size).toList();
        return new ListingData<>(new Page<>(searchRequest.searchText(), size, pageNumber, all.size(), content));
    }

    CredentialRow toRow(Credential credential) {
        return new CredentialRow(credential.name(), credential.type().id(), CredentialFormats.status(credential.status()),
                CredentialFormats.list(credential.hosts()), credentials.usedBy(credential.name()).size(),
                CredentialFormats.when(credential.lastUsedAt()), credential.description());
    }

    @Override
    public Object view(String id, HttpRequest httpRequest) {
        if (credentials.list().stream().noneMatch(c -> c.name().equals(id))) {
            // Created here as a consent: not a credential until the provider sends the browser back.
            return pendingConsents.get(id).map(ConsentView::of).orElseGet(() -> ConsentView.expired(id));
        }
        pendingConsents.forget(id);
        return detailView.getObject().load(id);
    }

    @Override
    public Class<?> viewClass() {
        return CredentialDetailView.class;
    }

    @Override
    public String getStyleForView() {
        return StyleConstants.FULL_WIDTH_WITH_PADDING;
    }

    @Override
    public CredentialForm edit(String id, HttpRequest httpRequest) {
        return CredentialForm.of(credentials.get(id));
    }

    /** Settings and hosts as the form says; the secrets only when one was typed (a rotation). */
    @Override
    public String save(HttpRequest httpRequest) {
        var form = httpRequest.getComponentState(CredentialForm.class);
        var current = credentials.get(form.name);
        var actor = caller();
        credentials.update(current.name(), form.changes(current.type()), actor);
        var typed = form.typedSecrets(current.type());
        if (!typed.isEmpty()) {
            credentials.rotate(current.name(), typed, actor);
        }
        return current.name();
    }

    @Override
    public Class<CredentialForm> creationFormClass() {
        return CredentialForm.class;
    }

    @Override
    public Class<CredentialForm> editorClass() {
        return CredentialForm.class;
    }

    @Override
    public CredentialForm creationForm(HttpRequest httpRequest) {
        return new CredentialForm();
    }

    @Override
    public String create(HttpRequest httpRequest) {
        var form = httpRequest.getComponentState(CredentialForm.class);
        if (form.isConsent()) {
            var service = oauth2.getIfAvailable();
            if (service == null) {
                throw new io.mateu.workflow.integration.credentials.CredentialException.Invalid(
                        "OAuth2 authorization code is not enabled on this engine.");
            }
            var start = service.startAuthorization(form.consent(), caller(),
                    CredentialFormats.callbackFromCurrentRequest(
                            io.mateu.workflow.integration.credentials.OAuth2Service.CALLBACK_PATH));
            pendingConsents.put(start);
            return start.credential();
        }
        return credentials.create(form.creation(), caller()).name();
    }

    @Override
    public void deleteAllById(List<String> ids, HttpRequest httpRequest) {
        var actor = caller();
        ids.forEach(id -> credentials.delete(id, actor));
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @ListToolbarButton(rowsSelectedRequired = true)
    @Label("Disable")
    public void disableSelected(List<CredentialRow> selectedRows) {
        var actor = caller();
        selectedRows.forEach(row -> credentials.disable(row.id(), "disabled from the console", actor));
    }

    @ListToolbarButton(rowsSelectedRequired = true)
    @Label("Enable")
    public void enableSelected(List<CredentialRow> selectedRows) {
        var actor = caller();
        selectedRows.stream()
                .filter(row -> credentials.get(row.id()).status() == CredentialStatus.DISABLED)
                .forEach(row -> credentials.enable(row.id(), actor));
    }

    private String caller() {
        var resolver = callerResolver == null ? null : callerResolver.getIfAvailable();
        var context = resolver == null ? null : resolver.current();
        return context == null ? null : context.subject();
    }
}
