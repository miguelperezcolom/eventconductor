package io.mateu.workflow.application.services;

import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.Value;
import io.mateu.workflow.domain.Variable;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What a task's form opens with: saved answers, else the process variable of the same id. */
class TaskFormValuesTest {

    private static Field input(String id, FieldDataType type) {
        return new Field(id, id, type, FieldStereotype.regular, false, "");
    }

    private static Field output(String id) {
        return new Field(id, id, FieldDataType.string, FieldStereotype.regular, false, "", List.of(), null, true);
    }

    private static Form form(Field... fields) {
        return new Form("f-1", "Refund", "", List.of(fields));
    }

    private static FormExecution task(List<Variable> variables, List<Value> values) {
        return FormExecution.builder().id("t-1").formId("f-1").variables(variables).values(values).build();
    }

    @Test
    void anOutputFieldShowsTheProcessVariableOfTheSameId() {
        var state = TaskFormValues.initial(form(output("guestName")),
                task(List.of(new Variable("guestName", "Ada Lovelace")), List.of()));

        assertThat(state).containsEntry("guestName", "Ada Lovelace");
    }

    @Test
    void anInputFieldStartsFromTheProcessVariableOfTheSameId() {
        var state = TaskFormValues.initial(form(input("amount", FieldDataType.number)),
                task(List.of(new Variable("amount", "120.50")), List.of()));

        assertThat(state).containsEntry("amount", "120.50");
    }

    @Test
    void aSavedAnswerWinsOverTheProcessVariable() {
        var state = TaskFormValues.initial(form(input("amount", FieldDataType.number)),
                task(List.of(new Variable("amount", "120.50")), List.of(new Value("amount", "100"))));

        assertThat(state).containsEntry("amount", "100");
    }

    @Test
    void anOutputFieldIgnoresAnAnswerSavedUnderItsId() {
        var state = TaskFormValues.initial(form(output("amount")),
                task(List.of(new Variable("amount", "120.50")), List.of(new Value("amount", "1"))));

        assertThat(state).containsEntry("amount", "120.50");
    }

    @Test
    void aBoolFieldReadsTheVariableAsABooleanAndDefaultsToFalse() {
        var state = TaskFormValues.initial(form(input("vip", FieldDataType.bool), input("urgent", FieldDataType.bool)),
                task(List.of(new Variable("vip", "true")), List.of()));

        assertThat(state).containsEntry("vip", true).containsEntry("urgent", false);
    }

    @Test
    void aVariableStillSealedIsNotShown() {
        var sealed = io.mateu.workflow.crypto.VariableEnvelope.PREFIX + "abc";
        var state = TaskFormValues.initial(form(output("iban")),
                task(List.of(new Variable("iban", sealed)), List.of()));

        assertThat(state).doesNotContainKey("iban");
    }

    @Test
    void aFieldWithNothingToShowIsAbsent() {
        var state = TaskFormValues.initial(form(input("comment", FieldDataType.string)), task(List.of(), List.of()));

        assertThat(state).doesNotContainKey("comment");
    }

    @Test
    void aDisplayElementOpensWithNoValueEvenWhenAVariableSharesItsId() {
        var header = new Field("guestName", null, null, null, false, null, List.of(), null, false,
                "header", "Refund for ${guestName}", null, null, null, null, null);
        var state = TaskFormValues.initial(form(header),
                task(List.of(new Variable("guestName", "Ada Lovelace")), List.of()));

        assertThat(state).doesNotContainKey("guestName");
    }

    @Test
    void aComponentThatAnswersOpensWithItsAnswerOrTheVariableLikeAnInputField() {
        var rating = new Field("rating", "Rating", FieldDataType.integer, null, false, null, List.of(), null, false,
                "component", null, null, null, "star-rating", null, null, null, true);
        assertThat(TaskFormValues.initial(form(rating), task(List.of(new Variable("rating", "3")), List.of())))
                .containsEntry("rating", "3");
        assertThat(TaskFormValues.initial(form(rating), task(List.of(new Variable("rating", "3")), List.of(new Value("rating", "5")))))
                .containsEntry("rating", "5");
    }
}
