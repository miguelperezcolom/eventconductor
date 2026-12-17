package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FormsAttributesTest {

    private static Field component(String id, Map<String, String> attributes) {
        return new Field(id, null, null, null, false, null, List.of(), null, false,
                "component", null, null, null, "star-rating", attributes, null);
    }

    /** The console rebuilds a saved form without a row's map: a save from it must not empty them. */
    @Test
    void aSaveFromTheConsoleKeepsTheStoredAttributesOfEachComponent() {
        var stored = new Form("f", "F", null, List.of(component("a", Map.of("value", "4")), component("b", Map.of("max", "5"))));
        var saved = new Form("f", "F renamed", null, List.of(component("b", Map.of()), component("a", Map.of("value", "3"))));

        var kept = Forms.keepComponentAttributes(saved, stored);

        assertThat(kept.name()).isEqualTo("F renamed");
        assertThat(kept.fields().get(0).attributes()).containsEntry("max", "5");
        assertThat(kept.fields().get(1).attributes()).containsEntry("value", "3");
    }
}
