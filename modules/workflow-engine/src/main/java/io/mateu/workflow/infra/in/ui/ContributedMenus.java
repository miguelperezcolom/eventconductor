package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.data.FieldLink;
import io.mateu.uidl.data.Menu;
import io.mateu.uidl.interfaces.Actionable;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Builds the menu groups that optional modules contribute to ({@link ConsoleMenuEntry}).
 *
 * <p>A group is a <em>top-level</em> menu of the shell, beside "Workflow", never inside it: a menu three
 * levels deep makes Mateu draw the whole application as tiles instead of a menu bar, which would change
 * every application embedding the engine's menu. A shell mounts it as a field:
 *
 * <pre>{@code
 * @Menu Menu integrations;
 *
 * public Home(ObjectProvider<ConsoleMenuEntry> entries) {
 *     integrations = ContributedMenus.integrations(entries);
 * }
 * }</pre>
 *
 * <p>A group with no entries is still returned, hidden: Mateu reads a menu field's value as it is,
 * so the field always holds a menu, and a hidden one shows nothing.
 */
public final class ContributedMenus {

    private ContributedMenus() {
    }

    public static Menu group(String group, String label, List<ConsoleMenuEntry> entries) {
        List<Actionable> links = (entries == null ? List.<ConsoleMenuEntry>of() : entries).stream()
                .filter(Objects::nonNull)
                .filter(entry -> group.equals(entry.group()))
                .sorted(Comparator.comparingInt(ConsoleMenuEntry::order).thenComparing(ConsoleMenuEntry::label))
                .map(entry -> (Actionable) FieldLink.builder()
                        .path("/" + entry.field())
                        .label(entry.label())
                        .serverSideType(entry.holder().getName())
                        .fieldName(entry.field())
                        .build())
                .toList();
        return Menu.builder()
                .path("/" + group)
                .label(label)
                .submenu(links)
                .hidden(links.isEmpty())
                .build();
    }

    public static Menu integrations(org.springframework.beans.factory.ObjectProvider<ConsoleMenuEntry> entries) {
        return integrations(entries == null ? List.of() : entries.orderedStream().toList());
    }

    public static Menu integrations(List<ConsoleMenuEntry> entries) {
        return group(ConsoleMenuEntry.INTEGRATIONS, "Integrations", entries);
    }
}
