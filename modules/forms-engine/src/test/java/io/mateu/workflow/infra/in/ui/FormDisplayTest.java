package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.data.Badge;
import io.mateu.uidl.data.Card;
import io.mateu.uidl.data.Div;
import io.mateu.uidl.data.Element;
import io.mateu.uidl.data.Image;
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

    /**
     * A dollar sign the author writes in front of a variable — a dollar amount — and a value that starts
     * with a brace must not meet as an interpolation: the text is escaped once the values are in.
     */
    @Test
    void aVariableRightAfterADollarSignIsStillNotEvaluatedByTheRenderer() {
        var vars = Map.of("amount", "{state.secret}", "note", "{state.x}");
        var text = (Text) FormDisplay.component(element("paragraph", "Total: $${amount}", null, null, null, null),
                vars, Map.of()).orElseThrow();
        assertThat(text.text()).isEqualTo("Total: \\${state.secret}");

        var component = (io.mateu.uidl.data.Element) FormDisplay.component(
                element("component", null, null, null, "star-rating", Map.of("title", "$${note}")),
                vars, Map.of("star-rating", "/c/star.js")).orElseThrow();
        assertThat(component.attributes().get("title")).isEqualTo("\\${state.x}");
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

    private static Field answering(String id, boolean required) {
        return new Field(id, "Rate your stay", FieldDataType.integer, null, required, "1 to 5", List.of(), null, false,
                "component", null, null, null, "star-rating", Map.of("max", "5"), null, null, true);
    }

    private static Field withSrc(String src) {
        return new Field("img", "Map of ${guest}", null, null, false, null, List.of(), null, false,
                "image", null, null, null, null, null, src);
    }

    @Test
    void aBadgeShowsItsTextInItsTone() {
        var badge = (Badge) FormDisplay.component(element("badge", "VIP ${guest}", null, "success", null, null), VARS, Map.of()).orElseThrow();
        assertThat(badge.text()).isEqualTo("VIP Bea");
        assertThat(badge.color()).isEqualTo("success");
        var plain = (Badge) FormDisplay.component(element("badge", "New", null, null, null, null), VARS, Map.of()).orElseThrow();
        assertThat(plain.color()).isEqualTo("normal");
    }

    @Test
    void aCardHasATitleASubtitleAndAMarkdownBodyWhoseVariablesReadAsText() {
        var card = (Card) FormDisplay.component(new Field("c", "Booking ${guest}", null, null, false, "Arrives ${guest}",
                List.of(), null, false, "card", "**Room** ${evil}", null, null, null, null, null), VARS, Map.of()).orElseThrow();
        assertThat(((Text) card.title()).text()).isEqualTo("Booking Bea");
        assertThat(((Text) card.subtitle()).text()).isEqualTo("Arrives Bea");
        assertThat(((Markdown) card.content()).markdown()).startsWith("**Room** ").doesNotContain("<b>");
    }

    @Test
    void entriesSharingARowAreLaidOutSideBySideAndTheRestOnALineOfTheirOwn() {
        var a = new Field("a", "A", FieldDataType.string, FieldStereotype.regular, false, null).withRow("names");
        var b = new Field("b", "B", FieldDataType.string, FieldStereotype.regular, false, null).withRow("names");
        var c = new Field("c", "C", FieldDataType.string, FieldStereotype.regular, false, null);
        var d = new Field("d", "D", FieldDataType.string, FieldStereotype.regular, false, null).withRow("names");
        var out = FormDisplay.layout(List.of(a, b, c, d), f -> Text.builder().text(f.id()).build());
        // a+b share a row; c alone; d starts a new row though it names the same one (rows are consecutive).
        assertThat(out).hasSize(3);
        var row = (Div) out.get(0);
        assertThat(row.children()).hasSize(2);
        assertThat(row.style()).contains("flex-wrap: wrap");
        assertThat(out.get(1)).isInstanceOf(Text.class);
        assertThat(((Div) out.get(2)).children()).hasSize(1);
    }

    @Test
    void aVariableInAnImageUrlIsUrlEncodedAndTheUrlMustStayOnThisServerOrHttps() {
        var vars = Map.of("guest", "Bea Ruiz", "room", "12/../../admin?x=1", "host", "https://evil.example");
        var ok = (Image) FormDisplay.component(withSrc("/maps/${room}.png"), vars, Map.of()).orElseThrow();
        assertThat(ok.src()).isEqualTo("/maps/12%2F..%2F..%2Fadmin%3Fx%3D1.png");
        assertThat(ok.alt()).isEqualTo("Map of Bea Ruiz");
        var https = (Image) FormDisplay.component(withSrc("https://cdn.example/${guest}.png"), vars, Map.of()).orElseThrow();
        assertThat(https.src()).isEqualTo("https://cdn.example/Bea%20Ruiz.png");
        // A variable cannot choose the host, nor downgrade to http.
        assertThat(FormDisplay.component(withSrc("${host}/x.png"), vars, Map.of()).orElseThrow()).isInstanceOf(Notice.class);
        assertThat(FormDisplay.component(withSrc("http://cdn.example/${guest}.png"), vars, Map.of()).orElseThrow()).isInstanceOf(Notice.class);
        // Without a variable the url is as written (the schema decides what is allowed).
        assertThat(((Image) FormDisplay.component(withSrc("http://cdn.example/a.png"), vars, Map.of()).orElseThrow()).src())
                .isEqualTo("http://cdn.example/a.png");
    }

    @Test
    void anAnsweringComponentIsBoundToTheStateAndReportsItsValueOnlyWhenEditable() {
        var registry = Map.of("star-rating", "/components/star-rating.js");
        var editable = (Div) FormDisplay.component(answering("rating", true), VARS, registry, true).orElseThrow();
        var label = (Text) editable.children().get(0);
        assertThat(label.text()).isEqualTo("Rate your stay *");
        var element = (Element) editable.children().get(1);
        assertThat(element.attributes()).containsEntry("value", "${state.rating}")
                .containsEntry("max", "5")
                .containsEntry("import", "/components/star-rating.js")
                .doesNotContainKey("readonly");
        assertThat(element.on()).containsEntry("value-changed", "answer-rating");

        var readOnly = (Div) FormDisplay.component(answering("rating", true), VARS, registry, false).orElseThrow();
        var shown = (Element) readOnly.children().get(1);
        assertThat(shown.attributes()).containsKey("readonly");
        assertThat(shown.on()).isNullOrEmpty();
    }

    @Test
    void anAnsweringComponentWhoseIdIsNotAPlainNameIsNotBound() {
        var registry = Map.of("star-rating", "/components/star-rating.js");
        assertThat(FormDisplay.component(answering("rating}-x", false), VARS, registry, true).orElseThrow())
                .isInstanceOf(Notice.class);
    }

    @Test
    void theAnswerIsTheEventsDetailValueOrThePlainDetail() {
        assertThat(FormDisplay.answered(Map.of("value", 4))).isEqualTo("4");
        assertThat(FormDisplay.answered("yes")).isEqualTo("yes");
        assertThat(FormDisplay.answered(Map.of("other", 1))).isNull();
        assertThat(FormDisplay.answered(Map.of("value", Map.of("x", 1)))).isNull();
        assertThat(FormDisplay.answered(null)).isNull();
    }

    private static List<io.mateu.uidl.fluent.Component> shown(String layout) {
        var fields = java.util.stream.Stream.of("a", "b", "c")
                .map(id -> new Field(id, id, FieldDataType.string, FieldStereotype.regular, true, null)).toList();
        return FormDisplay.layout(new io.mateu.workflow.domain.Form("f", "F", null, fields, List.of(), List.of(), layout),
                field -> Text.builder().text(field.id()).build());
    }

    @Test
    void aDrawingArrangesTheFieldsAndWhatItLeavesOutIsBelow() {
        var shown = shown("""
                {"type":"TabLayout","content":[{"type":"Tab","text":"${x}","content":[
                  {"type":"field","id":"c"},{"type":"field","id":"gone"}]}]}""");

        assertThat(shown).hasSize(3);
        var tab = ((io.mateu.uidl.data.TabLayout) shown.getFirst()).tabs().getFirst();
        assertThat(tab.label()).isEqualTo("\\${x}");
        assertThat(((io.mateu.uidl.data.VerticalLayout) tab.content()).content()).hasSize(1);
        assertThat(shown.subList(1, 3)).extracting(c -> ((Text) c).text()).containsExactly("a", "b");
    }

    @Test
    void withoutADrawingOrWithOneThatCannotBeReadTheFieldsFollowEachOther() {
        assertThat(shown(null)).extracting(c -> ((Text) c).text()).containsExactly("a", "b", "c");
        assertThat(shown("{not json")).hasSize(3);
    }
}
