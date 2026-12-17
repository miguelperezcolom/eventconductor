package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.data.Element;
import io.mateu.uidl.data.Markdown;
import io.mateu.uidl.data.Notice;
import io.mateu.uidl.data.Text;
import io.mateu.uidl.data.TextContainer;
import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.domain.Field;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FormDisplayTest {

    private static Field element(String element, String text, Integer level, String theme, String tag,
                                 Map<String, String> attributes) {
        return new Field("e", "Alt", null, null, false, "Ana, reception", List.of(), null, false,
                element, text, level, theme, tag, attributes, "/x.png");
    }

    private static final Map<String, String> VARS = Map.of("guest", "Bea", "evil", "${state.secret} \\ <b>x</b>");

    @Test
    void anInputFieldIsNotADisplayElement() {
        var input = new Field("c", "Comment", FieldDataType.string, FieldStereotype.regular, false, null);
        assertThat(FormDisplay.component(input, VARS, Map.of())).isEmpty();
    }

    @Test
    void aHeaderShowsTheVariableAsTextAtItsLevel() {
        var text = (Text) FormDisplay.component(element("header", "Welcome ${guest}", 3, null, null, null), VARS, Map.of()).orElseThrow();
        assertThat(text.text()).isEqualTo("Welcome Bea");
        assertThat(text.container()).isEqualTo(TextContainer.h3);
    }

    @Test
    void neitherTheAuthorsTextNorAVariableIsEverEvaluatedByTheRenderer() {
        var text = (Text) FormDisplay.component(element("paragraph", "Literal ${ 1+1 } and ${evil} and ${missing}.", null, null, null, null),
                VARS, Map.of()).orElseThrow();
        // ${ 1+1 } is not a variable name: kept as a literal. The value's ${ and \ are escaped.
        assertThat(text.text()).isEqualTo("Literal \\${ 1+1 } and \\${state.secret} \\\\ <b>x</b> and .");
    }

    @Test
    void markdownKeepsTheAuthorsMarkupButAVariableReadsAsText() {
        var md = (Markdown) FormDisplay.component(element("markdown", "**Guest:** ${evil}", null, null, null, null), VARS, Map.of()).orElseThrow();
        assertThat(md.markdown()).startsWith("**Guest:** ");
        assertThat(md.markdown()).contains("\\<b\\>x\\</b\\>").doesNotContain("<b>");
    }

    @Test
    void anErrorNoticeUsesTheRenderersDangerTone() {
        var notice = (Notice) FormDisplay.component(element("notice", "No deposit for ${guest}", null, "error", null, null), VARS, Map.of()).orElseThrow();
        assertThat(notice.theme()).isEqualTo("danger");
        assertThat(notice.text()).isEqualTo("No deposit for Bea");
        assertThat(((Notice) FormDisplay.component(element("notice", "x", null, null, null, null), VARS, Map.of()).orElseThrow()).theme()).isEqualTo("info");
    }

    @Test
    void aQuoteNamesWhoSaidIt() {
        var quote = (Element) FormDisplay.component(element("quote", "Late arrival, ${guest}", null, null, null, null), VARS, Map.of()).orElseThrow();
        assertThat(quote.name()).isEqualTo("blockquote");
        assertThat(quote.html()).isFalse();
        assertThat(quote.content()).isEqualTo("Late arrival, Bea\n— Ana, reception");
    }

    @Test
    void aRegisteredComponentLoadsTheOperatorsModuleNeverTheDefinitions() {
        var registry = Map.of("star-rating", "/components/star-rating.js");
        var c = (Element) FormDisplay.component(element("component", null, null, null, "star-rating",
                Map.of("value", "${guest}", "onclick", "steal()", "import", "https://evil.example/x.js")), VARS, registry).orElseThrow();
        assertThat(c.name()).isEqualTo("star-rating");
        assertThat(c.attributes()).containsEntry("value", "Bea")
                .containsEntry("import", "/components/star-rating.js")
                .doesNotContainKey("onclick");
    }

    @Test
    void anUnregisteredOrFrameworkComponentIsNotRendered() {
        assertThat(FormDisplay.component(element("component", null, null, null, "star-rating", null), VARS, Map.of()).orElseThrow())
                .isInstanceOf(Notice.class);
        assertThat(FormDisplay.component(element("component", null, null, null, "mateu-ui", null), VARS,
                Map.of("mateu-ui", "/x.js")).orElseThrow()).isInstanceOf(Notice.class);
        assertThat(FormDisplay.component(element("component", null, null, null, "star-rating", null), VARS,
                Map.of("star-rating", "http://plain.example/x.js")).orElseThrow()).isInstanceOf(Notice.class);
    }
}
