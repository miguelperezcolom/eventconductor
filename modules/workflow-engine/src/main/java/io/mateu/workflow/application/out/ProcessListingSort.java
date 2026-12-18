package io.mateu.workflow.application.out;

import io.mateu.workflow.domain.aggregates.Process;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.function.Function;

/**
 * The order the process listing was asked for — a column of the listing and a direction. Only the
 * columns below can be asked for: the field name a grid sends is looked up here, never written into a
 * query, and an unknown one means "no order asked for", which is newest first.
 *
 * <p>A process without the value (not started, not finished, no name) goes last in both directions,
 * and the id breaks ties, so paging through a sorted listing neither repeats nor skips a row.
 */
public record ProcessListingSort(Column column, boolean ascending) {

    /** The sortable columns of the listing. */
    public enum Column { NAME, BUSINESS_KEY, STATUS, CREATED, STARTED, FINISHED }

    /** The sort for a listing column as a grid names it ({@code name}, {@code businessKey}, …); null when it is not one. */
    public static ProcessListingSort of(String field, boolean ascending) {
        if (field == null) {
            return null;
        }
        var column = switch (field) {
            case "name" -> Column.NAME;
            case "businessKey" -> Column.BUSINESS_KEY;
            case "status" -> Column.STATUS;
            case "created" -> Column.CREATED;
            case "started" -> Column.STARTED;
            case "finished" -> Column.FINISHED;
            default -> null;
        };
        return column == null ? null : new ProcessListingSort(column, ascending);
    }

    /** The order on loaded processes — the in-memory stores' listing. */
    public Comparator<Process> comparator() {
        Comparator<Process> order = switch (column) {
            case NAME -> text(Process::getName);
            case BUSINESS_KEY -> text(Process::getBusinessKey);
            case STATUS -> text(p -> p.getStatus() == null ? null : p.getStatus().name());
            case CREATED -> moment(Process::getCreated);
            case STARTED -> moment(Process::getStarted);
            case FINISHED -> moment(Process::getFinished);
        };
        return order.thenComparing(Process::getId, Comparator.nullsLast(Comparator.<String>naturalOrder()));
    }

    private Comparator<Process> text(Function<Process, String> value) {
        Comparator<String> byText = ascending ? String.CASE_INSENSITIVE_ORDER : String.CASE_INSENSITIVE_ORDER.reversed();
        return Comparator.comparing(value, Comparator.nullsLast(byText));
    }

    private Comparator<Process> moment(Function<Process, LocalDateTime> value) {
        Comparator<LocalDateTime> byMoment = ascending ? Comparator.naturalOrder() : Comparator.reverseOrder();
        return Comparator.comparing(value, Comparator.nullsLast(byMoment));
    }
}
