package io.mateu.workflow.integration.polling.console;

import io.mateu.core.infra.declarative.orchestrators.crud.FilteredAutoCrud;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.ListToolbarButton;
import io.mateu.uidl.annotations.ReadOnly;
import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.data.Page;
import io.mateu.uidl.data.Pageable;
import io.mateu.uidl.data.Status;
import io.mateu.uidl.data.StatusType;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.integration.polling.PollState;
import io.mateu.workflow.integration.polling.PollTriggers;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

/**
 * The Polling page (Integrations menu): every poll trigger the engine runs — when it last polled, what it found,
 * when it polls next, its cursor and last error — and "Run now". Pausing a trigger is on the Event triggers page,
 * as for any trigger.
 */
@ReadOnly
public class PollingTriggers extends FilteredAutoCrud<PollFilters, PollRow> {

    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    final PollTriggers polls;

    public PollingTriggers(PollTriggers polls) {
        this.polls = polls;
    }

    @Override
    public Class filtersClass() {
        return PollFilters.class;
    }

    @Override
    public String title() {
        return "Polling";
    }

    @Override
    public CrudStore<PollRow> store() {
        return new CrudStore<>() {
            @Override
            public Optional<PollRow> findById(String id) {
                return rows().stream().filter(row -> row.id().equals(id)).findFirst();
            }

            @Override
            public String save(PollRow entity) {
                throw new UnsupportedOperationException("Poll triggers are declared in their definitions.");
            }

            @Override
            public List<PollRow> findAll() {
                return rows();
            }

            @Override
            public void deleteAllById(List<String> selectedIds) {
                throw new UnsupportedOperationException("Poll triggers are declared in their definitions.");
            }
        };
    }

    @Override
    public ListingData<PollRow> fetchRows(String searchText, PollFilters filters, Pageable pageable,
                                          HttpRequest httpRequest) {
        var onlyFailing = filters != null && Boolean.TRUE.equals(filters.onlyFailing());
        var needle = searchText == null ? "" : searchText.trim().toLowerCase();
        var rows = rows().stream()
                .filter(row -> !onlyFailing || row.status().type() == StatusType.DANGER)
                .filter(row -> needle.isEmpty() || row.id().toLowerCase().contains(needle))
                .toList();
        var from = Math.min(pageable.page() * pageable.size(), rows.size());
        var to = Math.min(from + pageable.size(), rows.size());
        return new ListingData<>(new Page<>(searchText, pageable.size(), pageable.page(), (long) rows.size(),
                rows.subList(from, to)));
    }

    /** Makes the selected triggers due now; each runs on the scheduler's next pass. */
    @ListToolbarButton(rowsSelectedRequired = true)
    @Label("Run now")
    public void runNowSelected(List<PollRow> selectedRows) {
        selectedRows.forEach(row -> polls.runNow(row.workflow(), row.trigger()));
    }

    List<PollRow> rows() {
        return polls.states().stream().map(this::toRow).toList();
    }

    PollRow toRow(PollState state) {
        Status status;
        if (polls.failing(state)) {
            status = new Status(StatusType.DANGER, "Failing");
        } else if (state.inFlight()) {
            status = new Status(StatusType.INFO, "Polling");
        } else if (state.lastOutcome() == null) {
            status = new Status(StatusType.NONE, "Not polled yet");
        } else {
            status = new Status(StatusType.SUCCESS, "OK");
        }
        var result = state.lastOutcome() == null ? "—"
                : state.lastOutcome() == PollState.Outcome.FAILED ? "failed (" + state.consecutiveFailures() + " in a row)"
                : (state.lastFound() == null ? 0 : state.lastFound()) + " found, "
                        + (state.lastStarted() == null ? 0 : state.lastStarted()) + " new";
        var detail = "Cursor: " + (state.cursor() == null ? "—" : state.cursor())
                + (state.lastError() == null ? "" : "\nLast error: " + state.lastError());
        return new PollRow(state.workflowId() + "/" + state.triggerId(), state.workflowId(), state.triggerId(), status,
                when(state.lastRunAt()), when(state.nextRunAt()), result, detail);
    }

    private static String when(Instant instant) {
        return instant == null ? "—" : WHEN.format(instant);
    }
}
