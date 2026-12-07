package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.data.FieldLink;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContributedMenusTest {

    static class Pages {
        Object b;
        Object a;
    }

    @Test
    void entriesAreLinksToTheirFieldsInOrder() {
        var menu = ContributedMenus.integrations(List.of(
                ConsoleMenuEntry.integration(20, "B", Pages.class, "b"),
                new ConsoleMenuEntry("other", 1, "Elsewhere", Pages.class, "a"),
                ConsoleMenuEntry.integration(10, "A", Pages.class, "a")));

        assertThat(menu.path()).isEqualTo("/integrations");
        assertThat(menu.label()).isEqualTo("Integrations");
        assertThat(menu.hidden()).isFalse();
        assertThat(menu.submenu()).extracting(a -> ((FieldLink) a).label()).containsExactly("A", "B");
        var first = (FieldLink) menu.submenu().get(0);
        assertThat(first.path()).isEqualTo("/a");
        assertThat(first.serverSideType()).isEqualTo(Pages.class.getName());
        assertThat(first.fieldName()).isEqualTo("a");
    }

    @Test
    void aGroupWithoutEntriesIsHidden() {
        assertThat(ContributedMenus.integrations(List.<ConsoleMenuEntry>of()).hidden()).isTrue();
        assertThat(ContributedMenus.integrations((List<ConsoleMenuEntry>) null).hidden()).isTrue();
    }

    @Test
    void anEntryNeedsItsParts() {
        assertThatThrownBy(() -> ConsoleMenuEntry.integration(1, " ", Pages.class, "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ConsoleMenuEntry.integration(1, "A", null, "a"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
