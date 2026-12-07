package io.mateu.workflow.integration.connectors.console;

import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.core.infra.declarative.orchestrators.crud.FilteredAutoCrud;
import io.mateu.uidl.annotations.ReadOnly;
import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.data.Page;
import io.mateu.uidl.data.Pageable;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.integration.connectors.ConnectorCatalog;
import io.mateu.workflow.integration.connectors.ConnectorRegistry;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The Connectors page (Integrations menu): the connectors this engine loaded — the bundled pack, the
 * classpath, {@code workflow.connectors.directories} — and the files that failed to load.
 *
 * <p>Read only, like Tasks: a connector is a file, versioned with the definitions that use it, never
 * edited on a page. What a page adds over the REST and MCP listings is the operations of each one, with
 * the {@code operation:} to paste into a step.
 */
@ReadOnly
public class Connectors extends FilteredAutoCrud<ConnectorFilters, ConnectorRow> {

    final ConnectorCatalog catalog;

    public Connectors(ConnectorCatalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public Class filtersClass() {
        return ConnectorFilters.class;
    }

    @Override
    public String title() {
        return "Connectors";
    }

    @Override
    public CrudStore<ConnectorRow> store() {
        return new CrudStore<>() {
            @Override
            public Optional<ConnectorRow> findById(String id) {
                return rows(true).stream().filter(row -> row.id().equals(id)).findFirst();
            }

            @Override
            public String save(ConnectorRow entity) {
                throw new UnsupportedOperationException("Connectors are files: change the .ecconnector file.");
            }

            @Override
            public List<ConnectorRow> findAll() {
                return rows(false);
            }

            @Override
            public void deleteAllById(List<String> selectedIds) {
                throw new UnsupportedOperationException("Connectors are files: remove the .ecconnector file.");
            }
        };
    }

    @Override
    public ListingData<ConnectorRow> fetchRows(String searchText, ConnectorFilters filters, Pageable pageable,
                                               HttpRequest httpRequest) {
        var all = filters != null && Boolean.TRUE.equals(filters.allVersions());
        var needle = searchText == null ? "" : searchText.trim().toLowerCase();
        var rows = rows(all).stream()
                .filter(row -> needle.isEmpty()
                        || row.id().toLowerCase().contains(needle)
                        || (row.title() != null && row.title().toLowerCase().contains(needle))
                        || (row.detail() != null && row.detail().toLowerCase().contains(needle)))
                .toList();
        var from = Math.min(pageable.page() * pageable.size(), rows.size());
        var to = Math.min(from + pageable.size(), rows.size());
        return new ListingData<>(new Page<>(searchText, pageable.size(), pageable.page(), (long) rows.size(),
                rows.subList(from, to)));
    }

    List<ConnectorRow> rows(boolean allVersions) {
        var rows = new java.util.ArrayList<>(catalog.list(allVersions).stream().map(Connectors::toRow).toList());
        for (ConnectorRegistry.LoadFailure failure : catalog.failures()) {
            var problems = String.join("\n", failure.problems());
            rows.add(new ConnectorRow("⚠ " + failure.location(), "Failed to load", "", "", 0,
                    problems.lines().findFirst().orElse(""), problems));
        }
        return rows;
    }

    static ConnectorRow toRow(ConnectorCatalog.ConnectorSummary connector) {
        var detail = connector.operations().stream()
                .map(op -> "operation: " + connector.id() + "/" + op.name()
                        + (op.title() == null ? "" : " — " + op.title())
                        + " (" + op.method() + " " + op.path() + ")")
                .collect(Collectors.joining("\n"));
        return new ConnectorRow(connector.ref(), connector.title(), connector.baseUrl(),
                String.join(", ", connector.authTypes() == null ? List.of() : connector.authTypes()),
                connector.operations().size(), connector.description(), detail);
    }
}
