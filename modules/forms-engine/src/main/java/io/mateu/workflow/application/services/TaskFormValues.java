package io.mateu.workflow.application.services;

import io.mateu.workflow.crypto.VariableEnvelope;
import io.mateu.workflow.domain.Field;
import io.mateu.uidl.data.FieldDataType;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.domain.FormExecution;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a task's form shows when it opens, field by field.
 *
 * <p>A field takes, in this order: the answer already saved on the task; else the process variable
 * of the same id the task was created with — an {@code output} field shows it read-only, an input
 * field starts from it so the person corrects a value rather than typing it again; else, for a
 * {@code bool}, {@code false}, so an untouched checkbox submits an answer. A variable or an answer
 * still sealed (no key here to open it) is not shown: a form never displays an envelope.
 */
public final class TaskFormValues {

    private TaskFormValues() {
    }

    /** Field id → the value the field opens with; a field with none is absent. */
    public static Map<String, Object> initial(Form form, FormExecution task) {
        var fields = form == null || form.fields() == null ? List.<Field>of() : form.fields();
        var variables = new HashMap<String, String>();
        if (task != null && task.variables() != null) {
            task.variables().stream()
                    .filter(v -> v != null && v.name() != null && v.value() != null
                            && !VariableEnvelope.isSealed(v.value()))
                    .forEach(v -> variables.put(v.name(), v.value()));
        }
        var answers = new HashMap<String, String>();
        if (task != null && task.values() != null) {
            task.values().stream()
                    .filter(v -> v != null && v.name() != null && v.value() != null
                            && !VariableEnvelope.isSealed(v.value()))
                    .forEach(v -> answers.put(v.name(), v.value()));
        }
        var state = new LinkedHashMap<String, Object>();
        for (var field : fields) {
            // A display element holds no value: it shows content, and nothing is submitted under its id — but a
            // web component that answers holds one, like an input field.
            if (field.id() == null || (field.display() && !field.answers())) {
                continue;
            }
            // An output shows the process's value, never an answer: it is not submitted, so an answer
            // under its id can only be a stale one from before it became an output.
            var text = field.output() ? variables.get(field.id())
                    : answers.getOrDefault(field.id(), variables.get(field.id()));
            if (text != null) {
                state.put(field.id(), FieldDataType.bool.equals(field.dataType()) ? Boolean.valueOf(text.trim()) : text);
            } else if (FieldDataType.bool.equals(field.dataType())) {
                state.put(field.id(), false);
            }
        }
        // Answers under names the form no longer declares stay where they were, as before.
        var outputs = fields.stream().filter(Field::output).map(Field::id).toList();
        answers.forEach((name, value) -> {
            if (!outputs.contains(name)) state.putIfAbsent(name, value);
        });
        return state;
    }
}
