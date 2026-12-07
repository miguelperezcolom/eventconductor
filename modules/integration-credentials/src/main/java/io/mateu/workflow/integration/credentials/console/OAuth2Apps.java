package io.mateu.workflow.integration.credentials.console;

import io.mateu.core.infra.declarative.orchestrators.crud.Crud;
import io.mateu.uidl.StyleConstants;
import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.data.Page;
import io.mateu.uidl.data.SearchRequest;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.integration.credentials.OAuth2Service;
import io.mateu.workflow.security.CallerResolver;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;

/**
 * The OAuth2 apps page (Integrations menu): the clients this engine is at OAuth2 providers, from configuration
 * or created here. People consent to an app to get an {@code oauth2-authorization-code} credential.
 */
public class OAuth2Apps extends Crud<Object, OAuth2AppForm, OAuth2AppForm, Object, OAuth2AppRow, String> {

    final OAuth2Service oauth2;
    final ObjectProvider<OAuth2AppDetailView> detailView;
    final ObjectProvider<CallerResolver> callerResolver;

    public OAuth2Apps(OAuth2Service oauth2, ObjectProvider<OAuth2AppDetailView> detailView,
                      ObjectProvider<CallerResolver> callerResolver) {
        this.oauth2 = oauth2;
        this.detailView = detailView;
        this.callerResolver = callerResolver;
    }

    @Override
    public String title() {
        return "OAuth2 apps";
    }

    @Override
    public Class<OAuth2AppRow> rowClass() {
        return OAuth2AppRow.class;
    }

    @Override
    public ListingData<OAuth2AppRow> search(SearchRequest searchRequest, HttpRequest httpRequest) {
        var needle = searchRequest.searchText() == null ? "" : searchRequest.searchText().trim().toLowerCase();
        var all = oauth2.listApps().stream()
                .filter(app -> needle.isEmpty() || app.name().toLowerCase().contains(needle)
                        || (app.description() != null && app.description().toLowerCase().contains(needle)))
                .map(app -> new OAuth2AppRow(app.name(), app.description(), app.source(),
                        CredentialFormats.list(app.hosts()), String.join(" ", app.scopes()),
                        oauth2.credentialsOf(app.name()).size()))
                .toList();
        var pageable = searchRequest.pageable();
        int size = pageable.size() > 0 ? pageable.size() : Math.max(1, all.size());
        int lastPage = Math.max(0, (all.size() - 1) / size);
        int pageNumber = Math.min(Math.max(pageable.page(), 0), lastPage);
        var content = all.stream().skip((long) pageNumber * size).limit(size).toList();
        return new ListingData<>(new Page<>(searchRequest.searchText(), size, pageNumber, all.size(), content));
    }

    @Override
    public Object view(String id, HttpRequest httpRequest) {
        return detailView.getObject().load(id);
    }

    @Override
    public Class<?> viewClass() {
        return OAuth2AppDetailView.class;
    }

    @Override
    public String getStyleForView() {
        return StyleConstants.FULL_WIDTH_WITH_PADDING;
    }

    @Override
    public OAuth2AppForm edit(String id, HttpRequest httpRequest) {
        throw new UnsupportedOperationException("Change an app with PATCH /workflow/api/oauth2/apps/" + id);
    }

    @Override
    public String save(HttpRequest httpRequest) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean canEdit() {
        return false;
    }

    @Override
    public boolean canDelete() {
        return false;
    }

    @Override
    public Class<OAuth2AppForm> creationFormClass() {
        return OAuth2AppForm.class;
    }

    @Override
    public OAuth2AppForm creationForm(HttpRequest httpRequest) {
        return new OAuth2AppForm();
    }

    @Override
    public String create(HttpRequest httpRequest) {
        var form = httpRequest.getComponentState(OAuth2AppForm.class);
        return oauth2.createApp(form.creation(), caller()).name();
    }

    @Override
    public void deleteAllById(List<String> ids, HttpRequest httpRequest) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    private String caller() {
        var resolver = callerResolver == null ? null : callerResolver.getIfAvailable();
        var context = resolver == null ? null : resolver.current();
        return context == null ? null : context.subject();
    }
}
