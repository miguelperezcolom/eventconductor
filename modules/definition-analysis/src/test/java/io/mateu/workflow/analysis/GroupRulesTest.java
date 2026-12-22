package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GroupRulesTest {

    private static GroupRules.Node step(String id, String type, String group, String... preconditions) {
        return new GroupRules.Node(id, type, group, List.of(preconditions), null, null, null);
    }

    private static GroupRules.Node compensable(String id, String group, String compensation, String... preconditions) {
        return new GroupRules.Node(id, "ACTION", group, List.of(preconditions), compensation, null, null);
    }

    private static List<GroupRules.Node> valid() {
        var nodes = new ArrayList<GroupRules.Node>();
        nodes.add(step("start", "START", null));
        nodes.add(compensable("hold", "reserve", "release", "start"));
        nodes.add(step("confirm", "ACTION", "reserve", "hold"));
        nodes.add(step("done", "END", null, "confirm"));
        nodes.add(step("offer", "ACTION", null));
        nodes.add(new GroupRules.Node("release", "ACTION", null, List.of(), null, "by-hand", null));
        nodes.add(step("by-hand", "USER_TASK", null));
        return nodes;
    }

    private static final List<GroupRules.Group> RESERVE = List.of(new GroupRules.Group("reserve", "offer", null));

    @Test
    void aWellFormedGroupAndFallbackPass() {
        assertThat(GroupRules.check(RESERVE, valid())).isEmpty();
    }

    @Test
    void aStepMustNameADeclaredGroup() {
        assertThat(GroupRules.check(List.of(), valid()))
                .anyMatch(e -> e.contains("names group 'reserve'"));
    }

    @Test
    void aGroupNeedsSteps() {
        var groups = List.of(new GroupRules.Group("reserve", "offer", null), new GroupRules.Group("empty", "offer", null));
        assertThat(GroupRules.check(groups, valid())).anyMatch(e -> e.contains("Group 'empty' has no steps"));
    }

    @Test
    void groupIdsAreUnique() {
        var groups = List.of(new GroupRules.Group("reserve", "offer", null), new GroupRules.Group("reserve", "offer", null));
        assertThat(GroupRules.check(groups, valid())).anyMatch(e -> e.contains("declared twice"));
    }

    @Test
    void aRouteMustExistAndBeOutsideTheGroup() {
        assertThat(GroupRules.check(List.of(new GroupRules.Group("reserve", "nowhere", null)), valid()))
                .anyMatch(e -> e.contains("does not exist"));
        assertThat(GroupRules.check(List.of(new GroupRules.Group("reserve", "offer", "confirm")), valid()))
                .anyMatch(e -> e.contains("onTimeout is step 'confirm', which is in the group"));
    }

    @Test
    void compensationsFallbacksAndTheFlowsEndsAreNotMembers() {
        var nodes = valid();
        nodes.replaceAll(n -> switch (n.id()) {
            case "release" -> new GroupRules.Node("release", "ACTION", "reserve", List.of(), null, "by-hand", null);
            case "by-hand" -> step("by-hand", "USER_TASK", "reserve");
            case "done" -> step("done", "END", "reserve", "confirm");
            default -> n;
        });
        var errors = GroupRules.check(RESERVE, nodes);
        assertThat(errors).anyMatch(e -> e.contains("'release' is a compensation"));
        assertThat(errors).anyMatch(e -> e.contains("'by-hand' is the fallback"));
        assertThat(errors).anyMatch(e -> e.contains("'done' is a END"));
    }

    @Test
    void aLoopMayNotReRunPartOfAGroup() {
        var nodes = valid();
        nodes.add(new GroupRules.Node("again", "ACTION", null, List.of("confirm"), null, null, "hold"));
        assertThat(GroupRules.check(RESERVE, nodes)).anyMatch(e -> e.contains("a loop may not re-run part of a group"));
    }

    @Test
    void onlyACompensationDeclaresAFallback() {
        var nodes = valid();
        nodes.replaceAll(n -> n.id().equals("confirm")
                ? new GroupRules.Node("confirm", "ACTION", "reserve", List.of("hold"), null, "by-hand", null) : n);
        assertThat(GroupRules.check(RESERVE, nodes)).anyMatch(e -> e.contains("only a compensation step may"));
    }

    @Test
    void aFallbackExistsIsNotACompensationAndHasNoPreconditions() {
        var nodes = valid();
        nodes.replaceAll(n -> n.id().equals("by-hand") ? step("by-hand", "USER_TASK", null, "start") : n);
        assertThat(GroupRules.check(RESERVE, nodes)).anyMatch(e -> e.contains("has preconditions"));

        var missing = valid();
        missing.replaceAll(n -> n.id().equals("release")
                ? new GroupRules.Node("release", "ACTION", null, List.of(), null, "ghost", null) : n);
        assertThat(GroupRules.check(RESERVE, missing)).anyMatch(e -> e.contains("'ghost', which does not exist"));
    }

    /** The process went on at a step that had run already: nothing ran, and it ended COMPLETED. */
    @Test
    void aRouteBackToAStepThatHasAlreadyRunIsRefused() {
        assertThat(GroupRules.check(List.of(new GroupRules.Group("reserve", "start", null)), valid()))
                .anyMatch(e -> e.contains("has already run"));
        var nodes = new ArrayList<>(valid());
        nodes.set(1, compensable("hold", "reserve", "release", "quote"));
        nodes.add(step("quote", "ACTION", null, "start"));
        assertThat(GroupRules.check(List.of(new GroupRules.Group("reserve", null, "quote")), nodes))
                .anyMatch(e -> e.contains("onTimeout is step 'quote'") && e.contains("has already run"));
    }

    /** The second failure went to a group already failed and cancelled: nothing ran, and the process ended COMPLETED. */
    @Test
    void groupsThatRouteIntoEachOtherAreRefused() {
        var nodes = new ArrayList<GroupRules.Node>();
        nodes.add(step("start", "START", null));
        nodes.add(step("a1", "ACTION", "a", "start"));
        nodes.add(step("b1", "ACTION", "b", "start"));
        nodes.add(step("c1", "ACTION", "c", "start"));
        nodes.add(step("done", "END", null, "a1", "b1", "c1"));
        var cycle = List.of(new GroupRules.Group("a", "b1", null), new GroupRules.Group("b", null, "c1"),
                new GroupRules.Group("c", "a1", null));
        assertThat(GroupRules.check(cycle, nodes)).filteredOn(e -> e.contains("route into each other"))
                .singleElement().satisfies(e -> assertThat(e).contains("[a, b, c]"));
        var chain = List.of(new GroupRules.Group("a", "b1", null), new GroupRules.Group("b", null, "c1"),
                new GroupRules.Group("c", "done", null));
        assertThat(GroupRules.check(chain, nodes)).noneMatch(e -> e.contains("route into each other"));
    }
}
