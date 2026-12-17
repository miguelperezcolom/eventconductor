package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.core.domain.ports.BeanProvider;
import io.mateu.core.infra.reflection.ReflectionInstanceFactory;
import io.mateu.workflow.domain.Form;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FormsAttributesTest {

    private static final ReflectionInstanceFactory FACTORY = new ReflectionInstanceFactory(new BeanProvider() {
        @Override
        public <T> T getBean(Class<T> clazz) {
            return null;
        }

        @Override
        public <T> Collection<T> getBeans(Class<T> clazz) {
            return List.of();
        }
    });

    /**
     * The console rebuilds a saved form from its state with Mateu's instance factory: a web component's
     * attributes (a map inside a row of the fields list) must come back, or a save from the console,
     * even unchanged, empties them. Mateu 3.0.13 dropped that map.
     */
    @Test
    void aFormRebuiltFromTheConsoleStateKeepsEachComponentsAttributes() {
        var star = new HashMap<String, Object>();
        star.put("id", "a");
        star.put("element", "component");
        star.put("tag", "star-rating");
        star.put("attributes", Map.of("value", "4", "max", "5"));
        var data = new HashMap<String, Object>();
        data.put("id", "f");
        data.put("name", "F");
        data.put("fields", List.of(star));

        Form form = FACTORY.newInstance(Form.class, data, null);

        assertThat(form.fields()).hasSize(1);
        assertThat(form.fields().get(0).tag()).isEqualTo("star-rating");
        assertThat(form.fields().get(0).attributes()).containsEntry("value", "4").containsEntry("max", "5");
    }
}
