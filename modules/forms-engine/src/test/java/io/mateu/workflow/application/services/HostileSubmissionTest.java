package io.mateu.workflow.application.services;

import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.application.services.FormSubmission.IncompleteSubmissionException;
import io.mateu.workflow.application.services.FormSubmission.InvalidSubmissionException;
import io.mateu.workflow.domain.FieldOption;
import io.mateu.workflow.application.services.FormSubmission.OversizedValueException;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.domain.Value;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * HARD-SUB-01..07 — what a submitted form is allowed to contain.
 *
 * <p>A task is completed over HTTP by whoever holds it, and what arrives is whatever was posted —
 * not whatever the page rendered. Until this was checked, every submitted name became a process
 * variable: a form could be completed with fields it does not have, and without the fields it says
 * are required. {@code required} was a client-side hint, and which variables a process carried into
 * its next step was the submitter's to choose.
 */
class HostileSubmissionTest {

    private Field field(String id, boolean required) {
        return new Field(id, "Label " + id, FieldDataType.string, FieldStereotype.regular, required, "");
    }

    private Form form(Field... fields) {
        return new Form("f-1", "Payment", "", List.of(fields));
    }

    private List<Value> accepted(Form form, Value... submitted) {
        return FormSubmission.accepted(form, List.of(submitted), "task-1");
    }

    /** HARD-SUB-01. What the form asked for gets through untouched. */
    @Test
    void theValuesTheFormDeclaresAreAccepted() {
        var result = accepted(form(field("amount", false), field("currency", false)),
                new Value("amount", "100"), new Value("currency", "EUR"));

        assertThat(result).containsExactly(new Value("amount", "100"), new Value("currency", "EUR"));
    }

    /**
     * HARD-SUB-02. Mass assignment, which is the whole reason this exists. A submitted name the
     * form does not declare is dropped rather than refused: the page's own component state
     * legitimately carries keys that are not fields, so refusing would break the UI, while
     * accepting would let a crafted POST decide what the next step reads.
     */
    @Test
    void aValueNamingNoFieldOfTheFormIsDropped() {
        var result = accepted(form(field("amount", false)),
                new Value("amount", "100"),
                new Value("approved", "true"),
                new Value("role", "admin"));

        assertThat(result)
                .as("only the field the form declares survives")
                .containsExactly(new Value("amount", "100"));
    }

    /** HARD-SUB-03. A required field that is not there stops the completion. */
    @Test
    void aMissingRequiredFieldIsRefused() {
        assertThatThrownBy(() -> accepted(form(field("amount", true), field("note", false)),
                new Value("note", "later")))
                .isInstanceOf(IncompleteSubmissionException.class)
                .hasMessageContaining("amount");
    }

    /** HARD-SUB-04. And so is one submitted empty, which is the same thing said politely. */
    @Test
    void aBlankRequiredFieldIsRefused() {
        assertThatThrownBy(() -> accepted(form(field("amount", true)), new Value("amount", "   ")))
                .isInstanceOf(IncompleteSubmissionException.class);
    }

    /**
     * HARD-SUB-05. A required field cannot be satisfied by a name the form does not declare —
     * the check has to run after the drop, or dropping would be the way around it.
     */
    @Test
    void anUndeclaredNameCannotSatisfyARequiredField() {
        assertThatThrownBy(() -> accepted(form(field("amount", true)),
                new Value("Amount", "100"), new Value("amount ", "100")))
                .isInstanceOf(IncompleteSubmissionException.class)
                .hasMessageContaining("amount");
    }

    /** HARD-SUB-06. One POST does not get to decide how much memory the engine spends. */
    @Test
    void anOversizedValueIsRefused() {
        var huge = "x".repeat(FormSubmission.MAX_VALUE_LENGTH + 1);

        assertThatThrownBy(() -> accepted(form(field("note", false)), new Value("note", huge)))
                .isInstanceOf(OversizedValueException.class)
                .hasMessageContaining("character limit");
    }

    /**
     * …and neither does one POST get to decide how many values the engine compares. Dropping the
     * undeclared ones is what protects the process, but it happens after every submitted value has
     * been held and looked up, so a submission with a million of them is answered by dropping a
     * million of them. The count is checked first, against what was sent rather than against what
     * the form declares.
     */
    @Test
    void aSubmissionWithAbsurdlyManyValuesIsRefusedBeforeTheyAreCompared() {
        var many = java.util.stream.IntStream.rangeClosed(0, FormSubmission.MAX_VALUES)
                .mapToObj(i -> new Value("v" + i, "x"))
                .toList();

        assertThatThrownBy(() -> FormSubmission.accepted(form(field("note", false)), many, "task-1"))
                .isInstanceOf(OversizedValueException.class)
                .hasMessageContaining(String.valueOf(FormSubmission.MAX_VALUES));
    }

    /** …and a large-but-reasonable one is not: a textarea holds a lot, legitimately. */
    @Test
    void aLargeButReasonableValueIsAccepted() {
        var big = "x".repeat(FormSubmission.MAX_VALUE_LENGTH);

        assertThat(accepted(form(field("note", false)), new Value("note", big))).hasSize(1);
    }

    /**
     * HARD-SUB-07. Hostile <em>content</em> is content. A value that reads as SQL or as a script
     * tag is accepted and passed through exactly as sent — it is escaped where it is rendered and
     * parameterised where it is queried, not mangled on the way in.
     */
    @Test
    void hostileContentInADeclaredFieldIsAcceptedUnchanged() {
        var payload = "'; DROP TABLE form_execution_entity; --<script>alert(1)</script>";

        assertThat(accepted(form(field("note", false)), new Value("note", payload)))
                .containsExactly(new Value("note", payload));
    }

    /**
     * HARD-SUB-08. A task whose form is gone accepts nothing. Nothing can be said about which
     * names are legitimate, and "cannot check" must not read as "everything is fine".
     */
    @Test
    void nothingIsAcceptedWhenTheFormIsNotInTheCatalogue() {
        assertThat(FormSubmission.accepted(null, List.of(new Value("amount", "100")), "task-1")).isEmpty();
    }

    /** No values at all is an empty submission: fine for a form that requires nothing. */
    @Test
    void aSubmissionWithNoValuesIsAcceptedWhenNothingIsRequired() {
        assertThat(FormSubmission.accepted(form(field("note", false)), null, "task-1")).isEmpty();
    }

    /** And refused when the form requires a field — a null value is as missing as an absent one. */
    @Test
    void aNullRequiredValueIsRefused() {
        assertThatThrownBy(() -> accepted(form(field("amount", true)), new Value("amount", null)))
                .isInstanceOf(IncompleteSubmissionException.class)
                .hasMessageContaining("amount");
    }

    /** A form that declares no fields accepts no values, rather than every value. */
    @Test
    void aFormWithoutFieldsAcceptsNothing() {
        var bare = new Form("f-1", "Ack", "", null);
        assertThat(FormSubmission.accepted(bare, List.of(new Value("anything", "x")), "task-1")).isEmpty();
    }

    private Field output(String id) {
        return new Field(id, "Label " + id, FieldDataType.string, FieldStereotype.regular, false, "",
                List.of(), null, true);
    }

    /**
     * An output field shows a process variable; a value posted under its id is dropped like an
     * undeclared name, so completing the task can never overwrite the variable it displays.
     */
    @Test
    void aValueForAnOutputFieldIsDropped() {
        var result = accepted(form(output("amount"), field("approved", true)),
                new Value("amount", "1"), new Value("approved", "true"));

        assertThat(result).containsExactly(new Value("approved", "true"));
    }

    /** A display element is shown, never asked: a value posted under its id is dropped too. */
    @Test
    void aValueUnderADisplayElementsIdIsDropped() {
        var header = new Field("intro", null, null, null, false, null, List.of(), null, false,
                "header", "Refund", null, null, null, null, null);
        var result = accepted(form(header, field("amount", false)),
                new Value("intro", "overwritten"), new Value("amount", "100"));

        assertThat(result).containsExactly(new Value("amount", "100"));
    }

    private static Field component(String id, boolean answers, FieldDataType type, boolean required, List<FieldOption> options) {
        return new Field(id, "Rating", type, null, required, null, options, null, false,
                "component", null, null, null, "star-rating", null, null, null, answers);
    }

    /** A web component that answers is submitted like an input field: accepted, and required when it says so. */
    @Test
    void anAnsweringComponentsValueIsAcceptedAndCanBeRequired() {
        var form = form(component("rating", true, FieldDataType.integer, true, List.of()));
        assertThat(accepted(form, new Value("rating", "4"))).containsExactly(new Value("rating", "4"));
        assertThatThrownBy(() -> accepted(form)).isInstanceOf(IncompleteSubmissionException.class);
    }

    /** One that does not answer is shown, never asked: its value is dropped like any display element's. */
    @Test
    void aComponentThatDoesNotAnswerHasItsValueDropped() {
        var form = form(component("rating", false, null, false, List.of()), field("comment", false));
        assertThat(accepted(form, new Value("rating", "4"), new Value("comment", "ok")))
                .containsExactly(new Value("comment", "ok"));
    }

    /** What a component reports is held to its declaration: its data type, and one of its options. */
    @Test
    void anAnsweringComponentsValueMustMatchItsTypeAndOptions() {
        assertThatThrownBy(() -> accepted(form(component("rating", true, FieldDataType.integer, false, List.of())),
                new Value("rating", "five"))).isInstanceOf(InvalidSubmissionException.class);
        assertThatThrownBy(() -> accepted(form(component("ok", true, FieldDataType.bool, false, List.of())),
                new Value("ok", "maybe"))).isInstanceOf(InvalidSubmissionException.class);
        var options = List.of(new FieldOption("low", "Low"), new FieldOption("high", "High"));
        assertThat(accepted(form(component("level", true, FieldDataType.string, false, options)), new Value("level", "high")))
                .containsExactly(new Value("level", "high"));
        assertThatThrownBy(() -> accepted(form(component("level", true, FieldDataType.string, false, options)),
                new Value("level", "root"))).isInstanceOf(InvalidSubmissionException.class);
    }

    /**
     * And so is every other answer: an input field's value is posted like a component's, by whoever
     * holds the task, and becomes a process variable. A select offering APPROVE and REJECT accepts
     * those two; an integer is a whole number; a date is a date.
     */
    @Test
    void anInputFieldsValueMustMatchItsTypeAndOptionsToo() {
        var decision = new Field("decision", "Decision", FieldDataType.string, FieldStereotype.select, true, null,
                List.of(new FieldOption("APPROVE", "Approve"), new FieldOption("REJECT", "Reject")));
        var amount = new Field("amount", "Amount", FieldDataType.integer, FieldStereotype.regular, false, null);
        var when = new Field("when", "When", FieldDataType.date, FieldStereotype.regular, false, null);
        var at = new Field("at", "At", FieldDataType.dateTime, FieldStereotype.regular, false, null);
        var sure = new Field("sure", "Sure", FieldDataType.bool, FieldStereotype.regular, false, null);
        var form = form(decision, amount, when, at, sure);

        assertThat(accepted(form, new Value("decision", "REJECT"), new Value("amount", "5"),
                new Value("when", "2026-10-19"), new Value("at", "2026-10-19T10:00"), new Value("sure", "true")))
                .hasSize(5);
        assertThat(accepted(form, new Value("decision", "APPROVE"), new Value("amount", ""), new Value("when", " ")))
                .as("an optional field left empty is not a wrong value").hasSize(3);
        assertThatThrownBy(() -> accepted(form, new Value("decision", "SUPER_APPROVE")))
                .isInstanceOf(InvalidSubmissionException.class).hasMessageContaining("'decision'")
                .hasMessageContaining("does not offer");
        assertThatThrownBy(() -> accepted(form, new Value("decision", "APPROVE"), new Value("amount", "five")))
                .isInstanceOf(InvalidSubmissionException.class).hasMessageContaining("'amount'");
        assertThatThrownBy(() -> accepted(form, new Value("decision", "APPROVE"), new Value("when", "not-a-date")))
                .isInstanceOf(InvalidSubmissionException.class).hasMessageContaining("'when'");
        assertThatThrownBy(() -> accepted(form, new Value("decision", "APPROVE"), new Value("at", "tomorrow")))
                .isInstanceOf(InvalidSubmissionException.class);
        assertThatThrownBy(() -> accepted(form, new Value("decision", "APPROVE"), new Value("sure", "maybe")))
                .isInstanceOf(InvalidSubmissionException.class);
    }

    /** Not checked against the options: a field that takes several of them, and an output (dropped anyway). */
    @Test
    void aFieldThatTakesSeveralChoicesIsNotHeldToOneOfThem() {
        var options = List.of(new FieldOption("a", "A"), new FieldOption("b", "B"));
        var several = new Field("tags", "Tags", FieldDataType.array, FieldStereotype.multiSelect, false, null, options);

        assertThat(accepted(form(several), new Value("tags", "[a, b]"))).containsExactly(new Value("tags", "[a, b]"));
    }
}
