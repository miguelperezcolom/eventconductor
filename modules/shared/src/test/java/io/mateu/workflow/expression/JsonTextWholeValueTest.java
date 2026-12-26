package io.mateu.workflow.expression;

import io.mateu.workflow.template.functions.TemplateFunctions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Both ways of reading JSON from an expression take the whole text or refuse it, never its beginning. */
class JsonTextWholeValueTest {

    @Test
    void jsonParseRefusesTextThatOnlyBeginsAsJson() {
        var functions = new TemplateFunctions(new org.apache.commons.jexl3.MapContext());
        for (var text : new String[] {"[4711] Login fails on Safari", "{\"order\":1}\n{\"order\":2}"}) {
            assertThatThrownBy(() -> functions.jsonParse(text)).hasMessageContaining("not valid JSON");
        }
    }

    @Test
    void jsonNamespaceParseRefusesTextThatOnlyBeginsAsJson() {
        for (var text : new String[] {"100 EUR", "{\"order\":1}\n{\"order\":2}"}) {
            assertThatThrownBy(() -> new JsonFunctions().parse(text)).hasMessage("Invalid JSON");
        }
    }
}
