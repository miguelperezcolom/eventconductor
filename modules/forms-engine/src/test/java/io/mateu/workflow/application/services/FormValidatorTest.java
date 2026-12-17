package io.mateu.workflow.application.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FormValidatorTest {

    private FormValidator validator;

    @BeforeEach
    void setUp() throws Exception {
        validator = new FormValidator();
        validator.init();
    }

    private Field field(String id) {
        return new Field(id, "Label " + id, FieldDataType.string, FieldStereotype.regular, false, "");
    }

    @Test
    void validFormPassesValidation() {
        var form = new Form("f-1", "My Form", "desc", List.of(field("f1")));
        assertThatNoException().isThrownBy(() -> validator.validate(form));
    }

    @Test
    void formWithoutNameFailsValidation() {
        var form = new Form("f-1", null, "desc", List.of(field("f1")));
        assertThatThrownBy(() -> validator.validate(form))
                .isInstanceOf(FormValidator.FormValidationException.class);
    }

    @Test
    void aFieldMayOfferOptions() {
        var decision = new Field("decision", "Decision", FieldDataType.string, FieldStereotype.radio,
                true, "", List.of(new io.mateu.workflow.domain.FieldOption("WALK", "Walk the guest"),
                        new io.mateu.workflow.domain.FieldOption("REJECT")));

        assertThatNoException().isThrownBy(() ->
                validator.validate(new Form("f-1", "My Form", "desc", List.of(decision))));
    }

    @Test
    void anOptionWithoutAValueFailsValidation() {
        var decision = new Field("decision", "Decision", FieldDataType.string, FieldStereotype.radio,
                true, "", List.of(new io.mateu.workflow.domain.FieldOption(null, "Walk the guest")));

        assertThatThrownBy(() -> validator.validate(new Form("f-1", "My Form", "desc", List.of(decision))))
                .isInstanceOf(FormValidator.FormValidationException.class);
    }

    @Test
    void anOptionLabelDefaultsToItsValue() {
        assertThat(new io.mateu.workflow.domain.FieldOption("REJECT").label()).isEqualTo("REJECT");
        assertThat(new io.mateu.workflow.domain.FieldOption("REJECT", "  ").label()).isEqualTo("REJECT");
    }

    @Test
    void aFieldMayFetchItsChoicesFromARestEndpoint() {
        var country = new Field("country", "Country", FieldDataType.string, FieldStereotype.select,
                true, "", List.of(), new io.mateu.workflow.domain.FieldOptionsSource(
                        "https://restcountries.com/v3.1/all", "cca2", "name.common"));

        assertThatNoException().isThrownBy(() ->
                validator.validate(new Form("f-1", "My Form", "desc", List.of(country))));
    }

    @Test
    void aFieldCannotBothListItsChoicesAndFetchThem() {
        var confused = new Field("country", "Country", FieldDataType.string, FieldStereotype.select,
                true, "", List.of(new io.mateu.workflow.domain.FieldOption("ES", "Spain")),
                new io.mateu.workflow.domain.FieldOptionsSource("https://restcountries.com/v3.1/all", "cca2", "name.common"));

        assertThatThrownBy(() -> validator.validate(new Form("f-1", "My Form", "desc", List.of(confused))))
                .isInstanceOf(FormValidator.FormValidationException.class);
    }

    @Test
    void aSourceWithoutAUrlFailsValidation() {
        var country = new Field("country", "Country", FieldDataType.string, FieldStereotype.select,
                true, "", List.of(), new io.mateu.workflow.domain.FieldOptionsSource(null, "cca2", "name.common"));

        assertThatThrownBy(() -> validator.validate(new Form("f-1", "My Form", "desc", List.of(country))))
                .isInstanceOf(FormValidator.FormValidationException.class);
    }

    private Field output(String id, boolean required) {
        return new Field(id, "Label " + id, FieldDataType.string, FieldStereotype.regular, required, "",
                List.of(), null, true);
    }

    @Test
    void anOutputFieldPassesValidation() {
        var form = new Form("f-1", "My Form", "desc", List.of(output("guestName", false), field("f1")));
        assertThatNoException().isThrownBy(() -> validator.validate(form));
    }

    @Test
    void anOutputFieldCannotBeRequired() {
        var form = new Form("f-1", "My Form", "desc", List.of(output("guestName", true)));
        assertThatThrownBy(() -> validator.validate(form))
                .isInstanceOf(FormValidator.FormValidationException.class);
    }

    private static Field element(String id, String element, String text, String theme, String tag,
                                 java.util.Map<String, String> attributes, String src) {
        return new Field(id, null, null, null, false, null, List.of(), null, false,
                element, text, null, theme, tag, attributes, src);
    }

    private void accepts(Field... fields) {
        assertThatNoException().isThrownBy(() ->
                validator.validate(new Form("f-1", "My Form", "desc", List.of(fields))));
    }

    private void refuses(Field... fields) {
        assertThatThrownBy(() -> validator.validate(new Form("f-1", "My Form", "desc", List.of(fields))))
                .isInstanceOf(FormValidator.FormValidationException.class);
    }

    @Test
    void displayElementsNeedNoLabelOrDataType() {
        accepts(element("h", "header", "Check ${guest}", null, null, null, null),
                element("p", "paragraph", "Text", null, null, null, null),
                element("m", "markdown", "**bold**", null, null, null, null),
                element("q", "quote", "Said", null, null, null, null),
                element("n", "notice", "Careful", "warning", null, null, null),
                element("d", "divider", null, null, null, null, null),
                element("i", "image", null, null, null, null, "/images/map.png"),
                element("c", "component", null, null, "star-rating", java.util.Map.of("max", "5", "value", "${score}"), null),
                field("comment"));
    }

    @Test
    void aTextElementWithoutTextIsRefused() {
        refuses(element("h", "header", null, null, null, null, null));
        refuses(element("n", "notice", "", null, null, null, null));
    }

    @Test
    void anUnknownElementOrThemeIsRefused() {
        refuses(element("x", "carousel", "t", null, null, null, null));
        refuses(element("n", "notice", "t", "purple", null, null, null));
    }

    @Test
    void aComponentNeedsAHyphenatedTagAndNoCodeAttributes() {
        refuses(element("c", "component", null, null, null, null, null));
        refuses(element("c", "component", null, null, "rating", null, null));
        refuses(element("c", "component", null, null, "star-rating", java.util.Map.of("onclick", "x()"), null));
        refuses(element("c", "component", null, null, "star-rating", java.util.Map.of("import", "https://evil.example/x.js"), null));
        refuses(element("c", "component", null, null, "star-rating", java.util.Map.of("src", "x"), null));
    }

    @Test
    void anImageLoadsOnlyFromThisServerOrHttp() {
        refuses(element("i", "image", null, null, null, null, null));
        refuses(element("i", "image", null, null, null, null, "javascript:alert(1)"));
        refuses(element("i", "image", null, null, null, null, "//evil.example/x.png"));
        accepts(element("i", "image", null, null, null, null, "https://cdn.example.com/x.png"));
    }

    @Test
    void aDisplayElementIsNeverRequiredOrAnOutput() {
        refuses(new Field("h", null, null, null, true, null, List.of(), null, false,
                "header", "t", null, null, null, null, null));
        refuses(new Field("h", null, null, null, false, null, List.of(), null, true,
                "header", "t", null, null, null, null, null));
    }

    @Test
    void anInputFieldStillNeedsItsLabelAndDataType() {
        refuses(new Field("x", null, FieldDataType.string, FieldStereotype.regular, false, null));
        refuses(new Field("x", "X", null, FieldStereotype.regular, false, null));
    }

    private static Field component(String id, Boolean answer, FieldDataType type, boolean required) {
        return new Field(id, "Rating", type, null, required, null, List.of(), null, false,
                "component", null, null, null, "star-rating", null, null, null, Boolean.TRUE.equals(answer));
    }

    @Test
    void badgesCardsAndRowsAreValid() {
        accepts(element("b", "badge", "VIP", "success", null, null, null),
                new Field("c", "Booking", null, null, false, "Subtitle", List.of(), null, false,
                        "card", "**Body**", null, null, null, null, null),
                field("first").withRow("names"), field("last").withRow("names"),
                element("img", "image", null, null, null, null, "/maps/${room}.png"));
    }

    @Test
    void aBadgeNeedsItsTextACardItsTitleAndARowAPlainName() {
        refuses(element("b", "badge", null, null, null, null, null));
        refuses(new Field("c", null, null, null, false, null, List.of(), null, false,
                "card", "Body", null, null, null, null, null));
        refuses(field("first").withRow("has space"));
    }

    @Test
    void aComponentThatAnswersMayBeRequiredAndTyped() {
        accepts(component("rating", true, FieldDataType.integer, true));
        accepts(component("comment", true, null, false));
    }

    @Test
    void aComponentThatDoesNotAnswerStillCannotBeRequired() {
        refuses(component("rating", false, null, true));
    }

    @Test
    void onlyAComponentAnswersAndItsIdIsAPlainName() {
        refuses(new Field("h", null, null, null, false, null, List.of(), null, false,
                "header", "Title", null, null, null, null, null, null, true));
        refuses(component("rating-stars", true, FieldDataType.integer, false));
        refuses(component("rating", true, FieldDataType.file, false));
    }
}
