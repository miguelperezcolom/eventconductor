package io.mateu.workflow.infra.in.ui.pages;

import static org.assertj.core.api.Assertions.assertThat;

import io.mateu.uidl.data.Direction;
import io.mateu.uidl.data.Sort;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Clicking a column header of the definitions list sorts it: it used to change the arrow and nothing else. */
class WorkflowDefinitionsSortTest {

    private static WorkflowDefinition definition(String id, String name, String namespace) {
        var wd = new WorkflowDefinition(id, name, 1, null, false, 0, false, null, 0, List.of());
        return namespace == null ? wd : wd.withNamespace(namespace);
    }

    private static final List<WorkflowDefinition> ALL = List.of(
            definition("airport", "Airport transfer", null),
            definition("refund", "Refund approval", "finance"),
            definition("booking", "booking onboarding", null),
            definition("minibar", "Minibar restock", "housekeeping"));

    private static List<String> ids(List<Sort> sort) {
        return ALL.stream().sorted(WorkflowDefinitions.orderOf(sort)).map(WorkflowDefinition::id).toList();
    }

    @Test
    void by_namespace_the_namespaced_definitions_come_first_either_way() {
        assertThat(ids(List.of(new Sort("namespace", Direction.ascending))))
                .containsExactly("refund", "minibar", "airport", "booking");
        assertThat(ids(List.of(new Sort("namespace", Direction.descending))))
                .startsWith("minibar", "refund");
    }

    @Test
    void by_name_case_insensitive_in_both_directions() {
        assertThat(ids(List.of(new Sort("name", Direction.ascending))))
                .containsExactly("airport", "booking", "minibar", "refund");
        assertThat(ids(List.of(new Sort("name", Direction.descending))))
                .containsExactly("refund", "minibar", "booking", "airport");
    }

    @Test
    void no_sort_keeps_the_repository_order() {
        assertThat(ids(List.of())).containsExactly("airport", "refund", "booking", "minibar");
        assertThat(ids(null)).containsExactly("airport", "refund", "booking", "minibar");
    }
}
