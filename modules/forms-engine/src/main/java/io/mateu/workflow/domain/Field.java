package io.mateu.workflow.domain;

import io.mateu.uidl.data.FieldDataType;
import io.mateu.uidl.data.FieldStereotype;

import java.util.List;
import java.util.Map;

public record Field(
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
        /** An {@code image}'s url: relative to this server, or http(s). Its alt text is the {@link #label}. */
        String src
) {

    public Field {
        options = options == null ? List.of() : List.copyOf(options);
        attributes = attributes == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(attributes));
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
     * True when the person answers this entry: an input field that is not an output. Only these are
     * submitted, accepted and can be required — an output shows a variable and a display element
     * shows content, and what arrives under either id is dropped.
     */
    public boolean asks() {
        return !output && !display();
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
