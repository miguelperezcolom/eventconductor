package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RouteRulesTest {

    private static RouteRules.Node step(String id, String type, String... preconditions) {
        return new RouteRules.Node(id, type, List.of(preconditions), null, null, null);
    }

    private static RouteRules.Node timingOut(String id, String onTimeoutStepId, String... preconditions) {
        return new RouteRules.Node(id, "ACTION", List.of(preconditions), onTimeoutStepId, null, null);
    }

    /** start → pre → charge (times out to cancel) → ship → done; cancel waits for charge, under a false guard. */
    private static List<RouteRules.Node> charge(String onTimeoutStepId) {
        var nodes = new ArrayList<RouteRules.Node>();
        nodes.add(step("start", "START"));
        nodes.add(step("pre", "ACTION", "start"));
        nodes.add(timingOut("charge", onTimeoutStepId, "pre"));
        nodes.add(step("ship", "ACTION", "charge"));
        nodes.add(step("done", "END", "ship"));
        nodes.add(step("cancel", "ACTION", "charge"));
        return nodes;
    }

    @Test
    void anOnTimeoutBranchDownstreamOfItsStepPasses() {
        assertThat(RouteRules.check(charge("cancel"))).isEmpty();
        assertThat(RouteRules.check(charge("done"))).as("timing out straight to an END").isEmpty();
        assertThat(RouteRules.check(charge(null))).isEmpty();
    }

    @Test
    void anOnTimeoutBranchMustExist() {
        assertThat(RouteRules.check(charge("cancel-bookng")))
                .containsExactly("Step 'charge' references unknown on-timeout step 'cancel-bookng'.");
    }

    @Test
    void aStepIsNotItsOwnOnTimeoutBranch() {
        assertThat(RouteRules.check(charge("charge")))
                .containsExactly("Step 'charge' cannot have itself as its on-timeout step.");
    }

    @Test
    void theStartIsNotAnOnTimeoutBranch() {
        assertThat(RouteRules.check(charge("start"))).singleElement().asString()
                .contains("'charge''s onTimeoutStepId is step 'start', the START");
    }

    @Test
    void aStepTheTimedOutOneWaitedForIsNotAnOnTimeoutBranch() {
        // Directly, and through other steps: either way it has completed before charge could time out.
        assertThat(RouteRules.check(charge("pre"))).singleElement().asString()
                .contains("'charge''s onTimeoutStepId is step 'pre', which 'charge' waits for");
        var twoBack = charge(null);
        twoBack.set(3, timingOut("ship", "pre", "charge"));
        assertThat(RouteRules.check(twoBack)).singleElement().asString().contains("which 'ship' waits for");
    }

    @Test
    void twoStepsDoNotTimeOutToEachOther() {
        var nodes = new ArrayList<RouteRules.Node>();
        nodes.add(step("start", "START"));
        nodes.add(timingOut("a", "b", "start"));
        nodes.add(timingOut("b", "a", "a"));
        assertThat(RouteRules.check(nodes)).singleElement().asString()
                .contains("'b''s onTimeoutStepId is step 'a', which 'b' waits for");
    }

    @Test
    void anEscalateToIsHeldToTheSameRulesAndLeavesExistenceToTheUserTaskRules() {
        var nodes = new ArrayList<RouteRules.Node>();
        nodes.add(step("start", "START"));
        nodes.add(new RouteRules.Node("approve", "USER_TASK", List.of("start"), null, List.of("start", "nowhere", "approve"), null));
        assertThat(RouteRules.check(nodes)).singleElement().asString()
                .contains("'approve''s escalateTo is step 'start', the START");
    }

    @Test
    void theEntryAndTheExitsOfTheFlowUndoNothing() {
        for (var type : List.of("START", "END", "CONTINUE_AS_NEW")) {
            var nodes = new ArrayList<RouteRules.Node>();
            nodes.add(step("start", "START"));
            nodes.add(new RouteRules.Node("book", "ACTION", List.of("start"), null, null, "edge"));
            nodes.add(step("edge", type, "book"));
            assertThat(RouteRules.check(nodes)).as(type).singleElement().asString()
                    .contains("'book''s compensationStepId is step 'edge', a " + type);
        }
        var nodes = new ArrayList<RouteRules.Node>();
        nodes.add(step("start", "START"));
        nodes.add(new RouteRules.Node("book", "ACTION", List.of("start"), null, null, "release"));
        nodes.add(step("release", "ACTION"));
        assertThat(RouteRules.check(nodes)).isEmpty();
    }

    /**
     * a times out to b, b times out back to a: when b times out, a has already run (it timed out), so nothing
     * handles b's timeout — both steps timed out and the process ended COMPLETED.
     */
    @Test
    void onTimeoutBranchesThatLeadBackToTheirStepAreRefused() {
        var nodes = new ArrayList<RouteRules.Node>();
        nodes.add(step("start", "START"));
        nodes.add(timingOut("a", "b", "start"));
        nodes.add(timingOut("b", "a"));
        nodes.add(step("done", "END", "a"));
        assertThat(RouteRules.check(nodes)).anySatisfy(error -> assertThat(error)
                .contains("'b''s onTimeoutStepId is step 'a'").contains("has already run"));

        // Through a third step, and through an escalation.
        var longer = new ArrayList<RouteRules.Node>();
        longer.add(step("start", "START"));
        longer.add(timingOut("a", "b", "start"));
        longer.add(new RouteRules.Node("b", "USER_TASK", List.of(), null, List.of("c"), null));
        longer.add(timingOut("c", "a"));
        longer.add(step("done", "END", "a"));
        assertThat(RouteRules.check(longer)).anySatisfy(error -> assertThat(error)
                .contains("'c''s onTimeoutStepId is step 'a'").contains("has already run"));
    }

    /** A chain of on-timeout branches that never comes back is what the feature is for. */
    @Test
    void aChainOfOnTimeoutBranchesPasses() {
        var nodes = new ArrayList<RouteRules.Node>();
        nodes.add(step("start", "START"));
        nodes.add(timingOut("a", "b", "start"));
        nodes.add(timingOut("b", "c"));
        nodes.add(step("c", "ACTION"));
        nodes.add(step("done", "END", "a"));
        assertThat(RouteRules.check(nodes)).isEmpty();
    }
}
