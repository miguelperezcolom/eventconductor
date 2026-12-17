package io.mateu.workflow.domain;

import java.util.Arrays;
import java.util.Optional;

/**
 * The kinds of display element a form can carry beside its input fields ({@link Field#element()}).
 * Shown, never asked: none of them is submitted or becomes a process variable.
 */
public enum FormElement {
    /** A heading, {@link Field#level()} 1–4. */
    header,
    /** A paragraph of plain text. */
    paragraph,
    /** Text in Markdown, rendered sanitized. */
    markdown,
    /** A quotation; {@link Field#description()} is who said it. */
    quote,
    /** A callout: {@link Field#theme()} info, success, warning or error. */
    notice,
    /** A horizontal rule. */
    divider,
    /** A picture: {@link Field#src()}, alt text {@link Field#label()}. */
    image,
    /**
     * A custom element the operator registered: {@link Field#tag()} + {@link Field#attributes()}. With
     * {@link Field#answer()} it answers like an input field.
     */
    component,
    /** A short label: {@link Field#text()}, tone {@link Field#theme()} like a notice's. */
    badge,
    /**
     * A card: title {@link Field#label()}, subtitle {@link Field#description()}, body {@link Field#text()}
     * in Markdown, rendered sanitized.
     */
    card;

    /** The element a field declares, if it is one this engine knows. */
    public static Optional<FormElement> of(Field field) {
        if (field == null || !field.display()) {
            return Optional.empty();
        }
        return Arrays.stream(values()).filter(e -> e.name().equals(field.element())).findFirst();
    }
}
