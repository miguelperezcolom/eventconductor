package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Step groups and compensation fallbacks as the engine reads and checks a definition. */
class StepGroupDefinitionTest {

    private static final YAMLMapper YAML = new YAMLMapper();

    private static final String VALID = """
            id: reserve
            name: Reserve
            groups:
              - { id: reserve, name: Reserve the stay, timeout: PT10M, onError: offer, onTimeout: escalate }
            steps:
              - { id: start, type: START, name: Start }
              - { id: hold, type: ACTION, name: Hold, topic: t, preconditionStepId: start, group: reserve,
                  compensable: true, compensationStepId: release }
              - { id: confirm, type: ACTION, name: Confirm, topic: t, preconditionStepId: hold, group: reserve }
              - { id: done, type: END, name: Done, preconditionStepId: confirm }
              - { id: offer, type: ACTION, name: Offer, topic: t }
              - { id: offered, type: END, name: Offered, preconditionStepId: offer }
              - { id: escalate, type: ACTION, name: Escalate, topic: t }
              - { id: escalated, type: END, name: Escalated, preconditionStepId: escalate }
              - { id: release, type: ACTION, name: Release, topic: t, onErrorStepId: by-hand }
              - { id: by-hand, type: ACTION, name: Release by hand, topic: t }
            """;

    private static WorkflowDefinition parse(String yaml) throws Exception {
        return YAML.readValue(yaml, WorkflowDefinition.class);
    }

    @Test
    void routesAndFallbacksNeedNoPreconditionsOfTheirOwn() throws Exception {
        var definition = parse(VALID);
        assertThatNoException().isThrownBy(definition::checkInvariants);
        assertThat(definition.group("reserve").timeout()).isEqualTo(600_000L);
        assertThat(definition.group("reserve").routeFor(true)).isEqualTo("escalate");
        assertThat(definition.group("reserve").routeFor(false)).isEqualTo("offer");
    }

    @Test
    void aStepCarriesItsGroupsSpecAtRuntime() throws Exception {
        var definition = parse(VALID);
        var hold = definition.steps().stream().filter(s -> s.id().equals("hold")).findFirst().orElseThrow();
        assertThat(definition.runtimeStep(hold).groupSpec().onError()).isEqualTo("offer");
        var offer = definition.steps().stream().filter(s -> s.id().equals("offer")).findFirst().orElseThrow();
        assertThat(definition.runtimeStep(offer).groupSpec()).isNull();
    }

    @Test
    void aRouteInsideItsGroupIsRefused() throws Exception {
        // offer, no longer a route, is given a way in so that the group's rule is the one that speaks.
        var definition = parse(VALID.replace("onError: offer,", "onError: confirm,")
                .replace("{ id: offer, type: ACTION, name: Offer, topic: t }",
                        "{ id: offer, type: ACTION, name: Offer, topic: t, preconditionStepId: done }"));
        assertThatThrownBy(definition::checkInvariants).hasMessageContaining("in the group");
    }

    @Test
    void aStepNamingAnUndeclaredGroupIsRefused() throws Exception {
        var definition = parse(VALID.replace("group: reserve }", "group: other }"));
        assertThatThrownBy(definition::checkInvariants).hasMessageContaining("'other'");
    }

    @Test
    void aFallbackOnANonCompensationIsRefused() throws Exception {
        var definition = parse(VALID.replace("preconditionStepId: hold, group: reserve }",
                "preconditionStepId: hold, group: reserve, onErrorStepId: by-hand }"));
        assertThatThrownBy(definition::checkInvariants).hasMessageContaining("compensation");
    }
}
