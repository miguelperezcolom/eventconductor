package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class BoundaryRulesTest {

    private static final Set<String> IDS = Set.of("reservar", "avisar", "recordar", "cancelar", "alternativas");

    private static List<String> check(Object... handlers) {
        return BoundaryRules.violations("reservar", "PROCESS", List.of(handlers), IDS);
    }

    @Test
    void theSuggestedShapeIsValid() {
        assertThat(check(
                Map.of("timer", "PT2H", "interrupting", true, "compensate", true, "goTo", "avisar"),
                Map.of("timer", "PT30M", "interrupting", false, "repeat", true, "goTo", "recordar"),
                Map.of("message", Map.of("name", "cancelar-reserva", "correlation", "bookingId"), "goTo", "cancelar"),
                Map.of("onEvent", Map.of("destination", "hotel", "type", "room.closed"), "goTo", "cancelar"),
                Map.of("error", "SIN_DISPONIBILIDAD", "goTo", "alternativas"),
                Map.of("error", List.of("HTTP_409", "TIMEOUT", "*"), "goTo", "alternativas"),
                Map.of("timer", 3_600_000, "goTo", "avisar"))).isEmpty();
        assertThat(BoundaryRules.violations("x", "ACTION", null, IDS)).isEmpty();
    }

    @Test
    void onlyAProcessStepIsAScope() {
        assertThat(BoundaryRules.violations("x", "ACTION", List.of(Map.of("timer", "PT1H", "goTo", "avisar")), IDS))
                .singleElement().asString().contains("boundary applies to PROCESS steps");
    }

    @Test
    void eachHandlerHasExactlyOneTriggerAndAGoTo() {
        assertThat(check(Map.of("goTo", "avisar"))).singleElement().asString().contains("needs a trigger");
        assertThat(check(Map.of("timer", "PT1H", "error", "X", "goTo", "avisar")))
                .singleElement().asString().contains("more than one trigger");
        assertThat(check(Map.of("timer", "PT1H"))).singleElement().asString().contains("goTo names the step");
        assertThat(check(Map.of("timer", "PT1H", "goTo", "nowhere"))).singleElement().asString()
                .contains("goTo 'nowhere' is not a step of this workflow");
        assertThat(check(Map.of("timer", "PT1H", "goTo", "reservar"))).singleElement().asString()
                .contains("cannot be the scope itself");
        assertThat(check(Map.of("timer", "two hours", "goTo", "avisar"))).singleElement().asString()
                .contains("not a positive ISO-8601 duration");
    }

    @Test
    void idsAreNamesAndUnique() {
        assertThat(check(Map.of("id", "a b", "timer", "PT1H", "goTo", "avisar"))).singleElement().asString()
                .contains("must be letters, digits");
        assertThat(check(Map.of("id", "plazo", "timer", "PT1H", "goTo", "avisar"),
                Map.of("id", "plazo", "timer", "PT2H", "goTo", "avisar"))).singleElement().asString()
                .contains("duplicate boundary id 'plazo'");
    }

    @Test
    void errorBoundariesInterruptAndNeitherRepeatNorCompensate() {
        assertThat(check(Map.of("error", "X", "interrupting", false, "goTo", "avisar")))
                .anyMatch(v -> v.contains("always interrupting"));
        assertThat(check(Map.of("error", "X", "compensate", true, "goTo", "avisar")))
                .anyMatch(v -> v.contains("neither repeat nor compensate"));
        assertThat(check(Map.of("error", "sin_hab", "goTo", "avisar")))
                .anyMatch(v -> v.contains("must be upper case"));
    }

    @Test
    void repeatAndCompensateNeedTheRightKindOfBoundary() {
        assertThat(check(Map.of("timer", "PT1H", "repeat", true, "goTo", "avisar")))
                .singleElement().asString().contains("repeat needs a non-interrupting timer");
        assertThat(check(Map.of("message", Map.of("name", "m"), "interrupting", false, "repeat", true, "goTo", "avisar")))
                .singleElement().asString().contains("repeat needs a non-interrupting timer");
        assertThat(check(Map.of("timer", "PT1H", "interrupting", false, "compensate", true, "goTo", "avisar")))
                .singleElement().asString().contains("compensate needs an interrupting boundary");
    }

    @Test
    void messagesAndEventsSayWhatTheyWaitFor() {
        assertThat(check(Map.of("message", Map.of("correlation", "x"), "goTo", "avisar")))
                .singleElement().asString().contains("message.name names the message");
        assertThat(check(Map.of("onEvent", Map.of("type", "t"), "goTo", "avisar")))
                .singleElement().asString().contains("onEvent names the destination and the type");
    }

    @Test
    void theGoToStepsAreTargets() {
        assertThat(BoundaryRules.targets(List.of(List.of(Map.of("timer", "PT1H", "goTo", "avisar")),
                List.of(Map.of("error", "X", "goTo", "alternativas"))))).containsExactlyInAnyOrder("avisar", "alternativas");
    }
}
