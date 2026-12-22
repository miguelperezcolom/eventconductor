package io.mateu.workflow.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FormDrawingTest {

    private static Map<String, Object> field(String id) {
        return Map.of("type", "FormField", "id", id, "label", "not the form's");
    }

    private static Map<String, Object> page(Object... content) {
        return Map.of("layout", Map.of("type", "VerticalLayout", "content", List.of(content)));
    }

    @Test
    void the_drawing_of_a_form_has_its_name() {
        assertThat(FormDrawing.namesFor("a.form.yaml")).containsExactly("a.ui.yaml", "a.ui.yml");
        assertThat(FormDrawing.namesFor("a.ecform")).contains("a.ui.yaml");
        assertThat(FormDrawing.namesFor("a.v2.form.yml")).contains("a.v2.ui.yaml");
        assertThat(FormDrawing.isDrawing("a.ui.yaml")).isTrue();
        assertThat(FormDrawing.isDrawing("ui.yaml")).isFalse();
        assertThat(FormDrawing.isForm("a.form.yaml")).isTrue();
        assertThat(FormDrawing.isForm("form.yaml")).isFalse();
    }

    @Test
    void it_says_where_each_field_goes_and_nothing_else_of_it() {
        var node = FormDrawing.read(page(
                Map.of("type", "FormLayout", "maxColumns", 2, "content", List.of(field("a"))),
                Map.of("type", "TabLayout", "tabs", List.of(Map.of("label", "More", "content", field("b")))),
                Map.of("type", "Card", "title", Map.of("type", "Text", "text", "Title"), "content", Map.of("type", "Separator"))),
                List.of("a", "b"));

        assertThat(node.content()).extracting(FormDrawing.Node::type).containsExactly("FormLayout", "TabLayout", "Card");
        assertThat(node.content().get(0).columns()).isEqualTo(2);
        assertThat(node.content().get(0).content()).containsExactly(new FormDrawing.Node("field", "a", null, null, null));
        assertThat(node.content().get(1).content().getFirst().text()).isEqualTo("More");
        assertThat(node.content().get(2).text()).isEqualTo("Title");
    }

    @Test
    void the_tree_can_be_the_whole_file_as_mateus_editor_writes_it() {
        assertThat(FormDrawing.read(Map.of("type", "VerticalLayout", "content", List.of(field("a"))), List.of("a")).content())
                .extracting(FormDrawing.Node::id).containsExactly("a");
    }

    @Test
    void what_a_form_cannot_show_is_refused_by_name() {
        assertThatThrownBy(() -> FormDrawing.read(page(field("a"), field("a"), field("gone"),
                Map.of("type", "Element", "name", "x-evil", "attributes", Map.of("import", "https://evil")),
                Map.of("type", "Button", "actionId", "complete")), List.of("a")))
                .hasMessageContaining("'a' twice").hasMessageContaining("'gone', which the form does not have")
                .hasMessageContaining("'Element'").hasMessageContaining("'Button'");
        assertThatThrownBy(() -> FormDrawing.read(Map.of("type", "UI"), List.of())).hasMessageContaining("'UI'");
        assertThatThrownBy(() -> FormDrawing.read(Map.of("layoutDelta", Map.of()), List.of())).hasMessageContaining("no 'layout'");
        assertThatThrownBy(() -> FormDrawing.read(null, List.of())).hasMessageContaining("no 'layout'");
    }
}
