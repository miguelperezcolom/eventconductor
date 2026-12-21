package io.mateu.workflow.domain;

import io.mateu.uidl.annotations.EditableOnlyWhenCreating;
import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;

import java.util.List;
import java.util.Map;

public record Field(
        /**
         * The name of the process variable the answer becomes, chosen by whoever writes the form. The
         * annotation says so to the console: without it Mateu takes a new row's {@code id} for one the
         * store assigns, and draws no input for it. An existing field shows it read-only; the visual
         * editor renames it.
         */
        @EditableOnlyWhenCreating
        String id,
        String label,
        FieldDataType dataType,
        FieldStereotype stereotype,
        boolean required,
        String description,
        /**
         * The choices this field offers, for the stereotypes that pick from a list — {@code radio},
         * {@code select}, {@code combobox}, {@code listBox}, {@code choice}. Empty for every other
         * field, and empty is what a field that takes free input means.
         */
        List<FieldOption> options,
        /**
         * Where the choices come from instead, when they are not written into the definition: a
         * REST endpoint the browser calls as the form renders. A field declares one or the other,
         * never both — the schema rejects a field that declares both.
         */
        FieldOptionsSource optionsSource,
        /**
         * Shown, not asked: the field displays the process variable of the same id, read-only, and
         * is never part of what completing the task submits — so it cannot overwrite that variable,
         * and it cannot be {@code required} (the schema refuses both together). For showing the
         * person what they are deciding on: the guest, the amount, the reason.
         */
        boolean output,
        /**
         * What this entry is when it is not an input: {@code header}, {@code paragraph},
         * {@code markdown}, {@code quote}, {@code notice}, {@code divider}, {@code image} or
         * {@code component}. Null — the default, and every entry before display elements existed —
         * means an input field. A display element is shown, never asked: it is never submitted, never
         * becomes a process variable and is never required. See {@link FormElement}.
         */
        String element,
        /**
         * The text a {@code header}, {@code paragraph}, {@code markdown}, {@code quote} or
         * {@code notice} shows. {@code ${name}} is replaced by the task's process variable of that
         * name (empty when there is none), as text: a variable never becomes markup.
         */
        String text,
        /** A {@code header}'s level, 1 to 4; 2 when absent. */
        Integer level,
        /** A {@code notice}'s tone: {@code info} (the default), {@code success}, {@code warning}, {@code error}. */
        String theme,
        /**
         * A {@code component}'s custom element name (it must contain a hyphen). Where its script comes
         * from is the operator's to say ({@code workflow.forms.web-components.<tag>}), never the
         * definition's.
         */
        String tag,
        /**
         * A {@code component}'s attributes, values interpolated like {@link #text}. Event handlers
         * ({@code on…}) and the names that load or run code are refused by the schema.
         */
        Map<String, String> attributes,
        /**
         * An {@code image}'s url: relative to this server, or http(s). Its alt text is the {@link #label}.
         * {@code ${name}} in it is replaced by the process variable, URL-encoded, and the url it makes must
         * then be relative to this server or https — otherwise a notice is shown instead of the image.
         */
        String src,
        /**
         * Entries with the same {@code row}, one after another, are shown side by side (wrapping on a
         * narrow screen). Absent: the entry takes a line of its own. Any entry may have one: an input
         * field, an output or a display element.
         */
        String row,
        /**
         * For a {@code component} only: the custom element answers, like an input field. Its value is
         * submitted under the entry's {@link #id} and checked like any field's ({@link #dataType},
         * {@link #required}, {@link #options}). The element reports a new value by dispatching a
         * {@code value-changed} event whose {@code detail.value} is the value, and receives the current
         * one in its {@code value} attribute.
         */
        boolean answer
) {

    public Field {
        options = options == null ? List.of() : List.copyOf(options);
        attributes = attributes == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(attributes));
    }

    /** An entry without a row or an answering component — the shape this record had before them. */
    public Field(String id, String label, FieldDataType dataType, FieldStereotype stereotype,
                 boolean required, String description, List<FieldOption> options,
                 FieldOptionsSource optionsSource, boolean output, String element, String text, Integer level,
                 String theme, String tag, Map<String, String> attributes, String src) {
        this(id, label, dataType, stereotype, required, description, options, optionsSource, output,
                element, text, level, theme, tag, attributes, src, null, false);
    }

    /** This entry with another {@link #row}. */
    public Field withRow(String row) {
        return new Field(id, label, dataType, stereotype, required, description, options, optionsSource, output,
                element, text, level, theme, tag, attributes, src, row, answer);
    }

    /** An input field — the shape this record had before display elements. */
    public Field(String id, String label, FieldDataType dataType, FieldStereotype stereotype,
                 boolean required, String description, List<FieldOption> options,
                 FieldOptionsSource optionsSource, boolean output) {
        this(id, label, dataType, stereotype, required, description, options, optionsSource, output,
                null, null, null, null, null, null, null);
    }

    /** True for a display element (a header, a notice, a web component…), false for an input field. */
    public boolean display() {
        return element != null && !element.isBlank();
    }

    /**
     * True when the person answers this entry: an input field that is not an output, or a web
     * component that {@link #answer answers}. Only these are submitted, accepted and can be required —
     * an output shows a variable and any other display element shows content, and what arrives under
     * either id is dropped.
     */
    public boolean asks() {
        return !output && (!display() || answers());
    }

    /** True for a web {@code component} that {@link #answer answers}: shown like an element, submitted like a field. */
    public boolean answers() {
        return answer && "component".equals(element);
    }

    /** An input field — the shape this record had before {@code output}. */
    public Field(String id, String label, FieldDataType dataType, FieldStereotype stereotype,
                 boolean required, String description, List<FieldOption> options,
                 FieldOptionsSource optionsSource) {
        this(id, label, dataType, stereotype, required, description, options, optionsSource, false);
    }

    /** A field whose choices, if any, are written into the definition. */
    public Field(String id, String label, FieldDataType dataType, FieldStereotype stereotype,
                 boolean required, String description, List<FieldOption> options) {
        this(id, label, dataType, stereotype, required, description, options, null, false);
    }

    /** A field that offers no fixed choices — the shape this record had before options existed. */
    public Field(String id, String label, FieldDataType dataType, FieldStereotype stereotype,
                 boolean required, String description) {
        this(id, label, dataType, stereotype, required, description, List.of(), null, false);
    }
}
