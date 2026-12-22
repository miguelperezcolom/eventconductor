package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.core.infra.declarative.orchestrators.crud.Crud;
import io.mateu.uidl.StyleConstants;
import io.mateu.uidl.annotations.ListToolbarButton;
import io.mateu.uidl.annotations.PageWidth;
import io.mateu.uidl.annotations.PageWidthStyle;
import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.data.NoFilters;
import io.mateu.uidl.data.Page;
import io.mateu.uidl.data.SearchRequest;
import io.mateu.uidl.fluent.GridLayout;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;

import java.util.List;

// Mateu 271 made Navigable<Detail,Id>.view() return the generic Detail type. Selecting a row shows a
// rich read-only WorkflowDefinitionDetailView (summary + steps + inline graph) which is not the
// WorkflowDefinition row, so this page extends Crud directly with an Object view type instead of
// AutoCrud<WorkflowDefinition> (which pins View = Row). Definitions are authored as YAML / imported
// from the classpath, git or DB (see the *WorkflowDefinitionRepository implementations) and are not
// created or edited from this admin page, so the CRUD write capabilities stay disabled.
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Service
@Scope("prototype")
@RequiredArgsConstructor
// Full width (uncapped) so the hosted table and the wide graph detail use the whole screen.
@PageWidth(PageWidthStyle.FULL_WIDTH)
public class WorkflowDefinitions extends Crud<Object, WorkflowDefinition, WorkflowDefinition, NoFilters, WorkflowDefinitionRow, String> {

    final WorkflowDefinitionDetailView detailView;
    final WorkflowDefinitionRepository repository;

    /** Namespaces: only the definitions the caller sees (workflow.security.namespaces.enabled). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.NamespaceAccess> namespaces;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.security.CallerResolver> callers;

    public CrudStore<WorkflowDefinition> store() {
        return repository;
    }

    @Override
    public Class<WorkflowDefinitionRow> rowClass() {
        return WorkflowDefinitionRow.class;
    }

    @Override
    public ListingData<WorkflowDefinitionRow> search(SearchRequest searchRequest, HttpRequest httpRequest) {
        var searchText = searchRequest.searchText();
        var pageable = searchRequest.pageable();
        var access = namespaces == null ? null : namespaces.getIfAvailable();
        var resolver = callers == null ? null : callers.getIfAvailable();
        var caller = resolver == null ? null : resolver.current();
        var all = repository.findAll().stream()
                .filter(wd -> access == null || access.lists(wd, caller, null))
                .filter(wd -> searchText == null || searchText.isBlank()
                        || wd.searchableText().toLowerCase().contains(searchText.toLowerCase()))
                .sorted(orderOf(pageable.sort()))
                .toList();
        // The page SIZE is the one asked for, not the rows this page happens to carry: past the
        // end that is 0, and the pager divides by it ("Page 3423 of Infinity"). A page beyond the
        // end serves the last real one, so a stale deep link recovers instead of an empty grid.
        int size = pageable.size() > 0 ? pageable.size() : all.size();
        int lastPage = size > 0 ? Math.max(0, (all.size() - 1) / size) : 0;
        int pageNumber = Math.min(Math.max(pageable.page(), 0), lastPage);
        var content = all.stream()
                .skip((long) pageNumber * size)
                .limit(size)
                .map(WorkflowDefinitionRow::of)
                .toList();
        return new ListingData<>(new Page<>(searchText, size, pageNumber, all.size(), content));
    }

    /**
     * The order the grid asked for by clicking a column header: name, namespace, description or tags,
     * case-insensitive, in either direction. A definition without the value (no namespace, no tags)
     * goes last both ways, so sorting by namespace brings the namespaced ones up instead of burying
     * them under the global ones. No sort asked for keeps the repository's order.
     */
    static java.util.Comparator<WorkflowDefinition> orderOf(List<io.mateu.uidl.data.Sort> sort) {
        java.util.Comparator<WorkflowDefinition> order = (a, b) -> 0;
        if (sort == null) return order;
        for (var s : sort) {
            if (s == null || s.field() == null) continue;
            java.util.function.Function<WorkflowDefinition, String> value = switch (s.field()) {
                case "name" -> WorkflowDefinition::name;
                case "namespace" -> WorkflowDefinition::namespace;
                case "description" -> WorkflowDefinition::description;
                case "tags" -> wd -> wd.tagsOrEmpty().isEmpty() ? null : String.join(", ", wd.tagsOrEmpty());
                case "id" -> WorkflowDefinition::id;
                default -> null;
            };
            if (value == null) continue;
            var text = s.direction() == io.mateu.uidl.data.Direction.descending
                    ? String.CASE_INSENSITIVE_ORDER.reversed() : String.CASE_INSENSITIVE_ORDER;
            order = order.thenComparing(wd -> blankToNull(value.apply(wd)), java.util.Comparator.nullsLast(text));
        }
        return order;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    // Read-only detail: summarised fields, the list of steps and an inline read-only graph.
    @Override
    public Object view(String id, HttpRequest httpRequest) {
        var access = namespaces == null ? null : namespaces.getIfAvailable();
        if (access != null) {
            var resolver = callers == null ? null : callers.getIfAvailable();
            io.mateu.workflow.infra.in.ui.ConsoleRefusals.shown(() -> access.refuseIfHidden(id,
                    resolver == null ? null : resolver.current(), "view workflow '" + id + "'"));
        }
        return detailView.load(id);
    }

    @Override
    public Class<?> viewClass() {
        return WorkflowDefinitionDetailView.class;
    }

    @Override
    public String getStyleForView() {
        return StyleConstants.FULL_WIDTH_WITH_PADDING;
    }

    // A definition is a scannable row of short fields; there is room for a real table, so pin it
    // instead of letting the auto weight-engine fall back to cards.
    @Override
    public GridLayout gridLayout() {
        return GridLayout.table;
    }

    @Override
    public boolean canEdit() {
        return false;
    }

    @Override
    public boolean canCreate() {
        return false;
    }

    @Override
    public boolean canDelete() {
        return false;
    }

    @Override
    public WorkflowDefinition edit(String id, HttpRequest httpRequest) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String save(HttpRequest httpRequest) {
        throw new UnsupportedOperationException();
    }

    @Override
    public WorkflowDefinition creationForm(HttpRequest httpRequest) {
        throw new UnsupportedOperationException();
    }

    @Override
    public String create(HttpRequest httpRequest) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void deleteAllById(List<String> ids, HttpRequest httpRequest) {
        throw new UnsupportedOperationException();
    }

    @ListToolbarButton
    public void importFromGithub() throws Exception {
        throw new Exception("No configured");
    }

}
