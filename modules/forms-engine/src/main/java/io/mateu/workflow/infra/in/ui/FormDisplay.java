package io.mateu.workflow.infra.in.ui;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.uidl.data.AccordionLayout;
import io.mateu.uidl.data.AccordionPanel;
import io.mateu.uidl.data.Badge;
import io.mateu.uidl.data.Card;
import io.mateu.uidl.data.Details;
import io.mateu.uidl.data.Div;
import io.mateu.uidl.data.Element;
import io.mateu.uidl.data.Image;
import io.mateu.uidl.data.Markdown;
import io.mateu.uidl.data.Notice;
import io.mateu.uidl.data.Separator;
import io.mateu.uidl.data.Tab;
import io.mateu.uidl.data.TabLayout;
import io.mateu.uidl.data.Text;
import io.mateu.uidl.data.TextContainer;
import io.mateu.uidl.data.VerticalLayout;
import io.mateu.uidl.fluent.Component;
import io.mateu.workflow.analysis.FormDrawing;
import io.mateu.workflow.crypto.VariableEnvelope;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.domain.FormElement;
import io.mateu.workflow.domain.FormExecution;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A form's display elements as the components a task page shows: a header, a paragraph, Markdown, a
 * quote, a notice, a divider, an image or a registered web component ({@link FormElement}).
 *
 * <p>Safety, in one place:
 * <ul>
 *   <li>{@code ${name}} becomes the task's process variable of that name — server-side, so the browser
 *   never sees an expression the definition wrote. The renderer interpolates {@code ${…}} in a text it
 *   receives, so everything that reaches it is escaped ({@code \} → {@code \\}, {@code ${} →
 *   {@code \${}): neither the author's text nor a variable's value is ever evaluated. In Markdown a
 *   variable's value is backslash-escaped instead, so it reads as text, never as markup.</li>
 *   <li>A sealed variable (no key here to open it) reads as empty: a form never shows an envelope.</li>
 *   <li>A {@code component} renders only when its tag is registered by the operator
 *   ({@code forms.web-components}); its module comes from there, never from the definition, and the
 *   framework's own elements ({@code mateu-*}) are refused whatever the registry says.</li>
 *   <li>An image's {@code src} may carry {@code ${name}}: the value is URL-encoded, so it can only fill a
 *   part of the url, and the url it makes must be relative to this server or https — a variable never
 *   decides which host the browser fetches from, nor downgrades it to http.</li>
 *   <li>A component that {@link Field#answers() answers} is bound to the page's state under its id (a plain
 *   identifier, the schema says so) and reports a new value through {@code value-changed}; what it reports
 *   is checked on submission like any field's value ({@code FormSubmission}).</li>
 * </ul>
 */
@lombok.extern.slf4j.Slf4j
public final class FormDisplay {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{\\s*([A-Za-z_][A-Za-z0-9_.-]*)\\s*}");
    private static final Pattern TAG = Pattern.compile("^[a-z][a-z0-9._]*-[a-z0-9._-]*$");
    private static final Pattern MODULE_URL = Pattern.compile("^(/(?!/)|https://)[^\\s\"'<>]*$");
    private static final Pattern ATTRIBUTE = Pattern.compile("^[a-z][a-z0-9-]*$");
    private static final java.util.Set<String> REFUSED_ATTRIBUTES = java.util.Set.of(
            "import", "src", "srcset", "href", "srcdoc", "formaction", "action", "style", "is", "slot");
    /** What an image's url must look like once a variable has been put into it. */
    private static final Pattern SAFE_INTERPOLATED_SRC = Pattern.compile("^(/(?!/)|https://)[^\\s\"'<>]*$");
    /** An answering component's id: bound in the page as {@code ${state.<id>}}, so a plain identifier. */
    private static final Pattern ANSWER_ID = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");

    /**
     * The action an answering component's {@code value-changed} event runs, followed by the entry's id. The
     * page that renders the component handles it ({@link #answered}).
     */
    public static final String ANSWER_ACTION = "answer-";
    /** The DOM event an answering component dispatches with its new value in {@code detail.value}. */
    public static final String VALUE_CHANGED = "value-changed";

    private FormDisplay() {
    }

    /** The task's process variables a display element may show: unsealed ones only. */
    public static Map<String, String> variables(FormExecution task) {
        var variables = new HashMap<String, String>();
        if (task != null && task.variables() != null) {
            task.variables().stream()
                    .filter(v -> v != null && v.name() != null && v.value() != null
                            && !VariableEnvelope.isSealed(v.value()))
                    .forEach(v -> variables.put(v.name(), v.value()));
        }
        return variables;
    }

    /**
     * The component a display element shows, or empty for an input field.
     *
     * @param webComponents the operator's registry: tag → module url
     */
    public static Optional<Component> component(Field field, Map<String, String> variables,
                                                Map<String, String> webComponents) {
        return component(field, variables, webComponents, false);
    }

    /**
     * The component a display element shows, or empty for an input field.
     *
     * @param webComponents the operator's registry: tag → module url
     * @param editable      whether the person may answer now: an answering component listens for its
     *                      {@code value-changed} only then, and is {@code readonly} otherwise
     */
    public static Optional<Component> component(Field field, Map<String, String> variables,
                                                Map<String, String> webComponents, boolean editable) {
        var element = FormElement.of(field);
        if (element.isEmpty()) {
            return field.display()
                    ? Optional.of(notice("This form uses an element this engine does not know: " + field.element(), "warning"))
                    : Optional.empty();
        }
        var vars = variables == null ? Map.<String, String>of() : variables;
        return Optional.of(switch (element.get()) {
            case header -> Text.builder()
                    .text(text(field.text(), vars))
                    .container(heading(field.level()))
                    .build();
            case paragraph -> Text.builder()
                    .text(text(field.text(), vars))
                    .container(TextContainer.p)
                    .build();
            case markdown -> Markdown.builder()
                    .markdown(markdown(field.text(), vars))
                    .build();
            case quote -> quote(field, vars);
            case notice -> notice(text(field.text(), vars), field.theme());
            case divider -> new Separator();
            case image -> image(field, vars);
            case component -> webComponent(field, vars, webComponents == null ? Map.of() : webComponents, editable);
            case badge -> Badge.builder()
                    .text(text(field.text(), vars))
                    .color(badgeColor(field.theme()))
                    .pill(true)
                    .build();
            case card -> Card.builder()
                    .title(Text.builder().text(text(field.label(), vars)).container(TextContainer.h4).build())
                    .subtitle(field.description() == null || field.description().isBlank() ? null
                            : Text.builder().text(text(field.description(), vars)).container(TextContainer.span).build())
                    .content(field.text() == null || field.text().isBlank() ? null
                            : Markdown.builder().markdown(markdown(field.text(), vars)).build())
                    .style("width: 100%;")
                    .build();
        });
    }

    /**
     * The form's entries as the page shows them, in order: consecutive entries with the same {@link Field#row}
     * side by side in one row that wraps on a narrow screen, every other entry on a line of its own.
     *
     * @param render the component of one entry (a display element or an input field)
     */
    public static List<Component> layout(List<Field> fields, Function<Field, Component> render) {
        var out = new ArrayList<Component>();
        var i = 0;
        while (i < fields.size()) {
            var field = fields.get(i);
            var row = field.row();
            if (row == null || row.isBlank()) {
                out.add(render.apply(field));
                i++;
                continue;
            }
            var cells = new ArrayList<Component>();
            while (i < fields.size() && row.equals(fields.get(i).row())) {
                cells.add(render.apply(fields.get(i)));
                i++;
            }
            out.add(sideBySide(cells));
        }
        return out;
    }

    /**
     * The form as the page shows it: as its drawing arranges it, when it has one, and what the drawing
     * leaves out below — a required field nobody can see would make the task impossible to complete.
     *
     * @param render the component of one entry (a display element or an input field)
     */
    public static List<Component> layout(Form form, Function<Field, Component> render) {
        FormDrawing.Node drawing = null;
        try {
            drawing = form.layout() == null || form.layout().isBlank() ? null
                    : JsonSerializer.pojoFromJson(form.layout(), FormDrawing.Node.class);
        } catch (Exception e) {
            log.warn("The drawing of form '{}' could not be read; its entries are shown in order", form.id(), e);
        }
        if (drawing == null) {
            return layout(form.fields(), render);
        }
        var pending = new LinkedHashMap<String, Field>();
        form.fields().forEach(field -> pending.put(field.id(), field));
        var out = new ArrayList<Component>();
        drawn(drawing, pending, render).ifPresent(out::add);
        out.addAll(layout(List.copyOf(pending.values()), render));
        return out;
    }

    private static Optional<Component> drawn(FormDrawing.Node node, Map<String, Field> pending,
                                             Function<Field, Component> render) {
        if (node.type().equals("field")) {
            // gone from the form since it was drawn: nothing to show
            return Optional.ofNullable(pending.remove(node.id())).map(render);
        }
        var title = node.text() == null ? "" : escapeTemplate(node.text());
        var content = new ArrayList<Component>();
        if (!node.type().equals("TabLayout") && !node.type().equals("AccordionLayout")) {
            node.content().forEach(child -> drawn(child, pending, render).ifPresent(content::add));
        }
        return Optional.of(switch (node.type()) {
            case "Text" -> Text.builder().text(title).container(TextContainer.p).build();
            case "Separator" -> new Separator();
            case "HorizontalLayout", "FormRow" -> sideBySide(content);
            case "FormLayout" -> columns(content, node.columns() == null ? 2 : node.columns());
            case "FormSection", "FormSubSection" -> titled(title, node.type().equals("FormSection") ? TextContainer.h3 : TextContainer.h4, content);
            case "Card" -> Card.builder()
                    .title(title.isEmpty() ? null : Text.builder().text(title).container(TextContainer.h4).build())
                    .content(stacked(content))
                    .style("width: 100%;")
                    .build();
            case "Details" -> Details.builder()
                    .summary(Text.builder().text(title).build())
                    .content(stacked(content))
                    .opened(true)
                    .style("width: 100%;")
                    .build();
            case "TabLayout" -> TabLayout.builder()
                    .tabs(node.content().stream().map(tab -> Tab.builder()
                            .label(tab.text() == null ? "" : escapeTemplate(tab.text()))
                            .content(stacked(all(tab, pending, render)))
                            .build()).toList())
                    .style("width: 100%;")
                    .build();
            case "AccordionLayout" -> AccordionLayout.builder()
                    .panels(node.content().stream().map(panel -> AccordionPanel.builder()
                            .label(panel.text() == null ? "" : escapeTemplate(panel.text()))
                            .content(stacked(all(panel, pending, render)))
                            .build()).toList())
                    .style("width: 100%;")
                    .build();
            default -> stacked(content);
        });
    }

    private static List<Component> all(FormDrawing.Node node, Map<String, Field> pending, Function<Field, Component> render) {
        return node.content().stream().flatMap(child -> drawn(child, pending, render).stream()).toList();
    }

    private static Component stacked(List<Component> content) {
        return VerticalLayout.builder().content(content).style("width: 100%;").build();
    }

    private static Component titled(String title, TextContainer heading, List<Component> content) {
        var out = new ArrayList<Component>();
        if (!title.isEmpty()) {
            out.add(Text.builder().text(title).container(heading).build());
        }
        out.addAll(content);
        return stacked(out);
    }

    /** Each on its share of the line, and below one another on a narrow screen. */
    private static Component sideBySide(List<Component> content) {
        return new Div(null, content.stream()
                .map(cell -> (Component) new Div(null, List.of(cell), "flex: 1 1 14rem; min-width: min(14rem, 100%);", null))
                .toList(),
                "display: flex; flex-wrap: wrap; gap: 0 var(--lumo-space-l, 1.5rem); align-items: flex-start; width: 100%;",
                null);
    }

    private static Component columns(List<Component> content, int columns) {
        // at most that many: a column narrower than 12rem moves to the next line
        return new Div(null, content, "display: grid; width: 100%; gap: 0 var(--lumo-space-l, 1.5rem); grid-template-columns:"
                + " repeat(auto-fill, minmax(max(min(12rem, 100%), calc((100% - " + (columns - 1) * 1.5 + "rem) / " + columns + ")), 1fr));", null);
    }

    private static String badgeColor(String theme) {
        return switch (theme == null ? "info" : theme) {
            case "success" -> "success";
            case "warning" -> "warning";
            case "error" -> "error";
            default -> "normal";
        };
    }

    /**
     * An image; {@code ${name}} in its url is the variable, URL-encoded. A url that has a variable in it and
     * does not come out relative to this server or https shows a notice instead: what the variable holds must
     * not choose the host, or the scheme, the browser loads from.
     */
    private static Component image(Field field, Map<String, String> vars) {
        var template = field.src() == null ? "" : field.src();
        var src = template;
        if (VARIABLE.matcher(template).find()) {
            var out = new StringBuilder();
            Matcher m = VARIABLE.matcher(template);
            int last = 0;
            while (m.find()) {
                out.append(template, last, m.start());
                out.append(URLEncoder.encode(vars.getOrDefault(m.group(1), ""), StandardCharsets.UTF_8).replace("+", "%20"));
                last = m.end();
            }
            out.append(template.substring(last));
            src = out.toString();
            if (!SAFE_INTERPOLATED_SRC.matcher(src).matches()) {
                return notice("This image is not shown: its address, once filled in, is not on this server or https.",
                        "warning");
            }
        }
        return Image.builder()
                .src(escapeTemplate(src))
                .alt(field.label() == null ? "" : text(field.label(), vars))
                .style("max-width: 100%;")
                .build();
    }

    private static TextContainer heading(Integer level) {
        return switch (level == null ? 2 : level) {
            case 1 -> TextContainer.h1;
            case 3 -> TextContainer.h3;
            case 4 -> TextContainer.h4;
            default -> TextContainer.h2;
        };
    }

    private static Component quote(Field field, Map<String, String> vars) {
        var cite = field.description() == null || field.description().isBlank() ? ""
                : "\n— " + field.description();
        return Element.builder()
                .name("blockquote")
                .attributes(Map.of())
                .content(text(field.text(), vars) + escapeTemplate(cite))
                .style("margin: .5rem 0; padding: .25rem 1rem; border-left: 4px solid var(--lumo-contrast-30pct, #cbd5e1);"
                        + " color: var(--lumo-secondary-text-color, #475569); font-style: italic; white-space: pre-line;")
                .html(false)
                .build();
    }

    private static Notice notice(String text, String theme) {
        return Notice.builder()
                .text(text)
                // The renderer's name for the red one is "danger"; the definition's is "error".
                .theme(theme == null || theme.isBlank() ? "info" : "error".equals(theme) ? "danger" : theme)
                .build();
    }

    private static Component webComponent(Field field, Map<String, String> vars, Map<String, String> registry,
                                          boolean editable) {
        var tag = field.tag();
        var module = tag == null ? null : registry.get(tag);
        if (tag == null || !TAG.matcher(tag).matches() || tag.startsWith("mateu-")
                || module == null || !MODULE_URL.matcher(module).matches()) {
            return notice("The component " + escapeTemplate(String.valueOf(tag))
                    + " is not available here: it is not registered under forms.web-components.", "warning");
        }
        var attributes = new LinkedHashMap<String, String>();
        if (field.attributes() != null) {
            field.attributes().forEach((name, value) -> {
                // Also refused by the schema; checked again here because a stored form outlives the schema
                // it was saved under.
                if (name != null && ATTRIBUTE.matcher(name).matches() && !name.startsWith("on")
                        && !REFUSED_ATTRIBUTES.contains(name)) {
                    attributes.put(name, text(value, vars));
                }
            });
        }
        attributes.put("import", module);
        if (!field.answers()) {
            return Element.builder()
                    .name(tag)
                    .attributes(attributes)
                    .content("")
                    .html(false)
                    .build();
        }
        if (field.id() == null || !ANSWER_ID.matcher(field.id()).matches()) {
            return notice("The component " + escapeTemplate(tag) + " cannot answer: its id must be a plain name.", "warning");
        }
        // Bound, not frozen: the renderer re-evaluates ${state.<id>} on every state update, so the element
        // shows the answer as it stands (saved, prefilled from the variable, or just reported).
        attributes.put("value", "${state." + field.id() + "}");
        if (!editable) {
            attributes.put("readonly", "");
        }
        var element = Element.builder()
                .name(tag)
                .attributes(attributes)
                .content("")
                .html(false);
        if (editable) {
            element.on(Map.of(VALUE_CHANGED, ANSWER_ACTION + field.id()));
        }
        var cell = new ArrayList<Component>();
        if (field.label() != null && !field.label().isBlank()) {
            cell.add(Text.builder()
                    .text(text(field.label(), vars) + (field.required() ? " *" : ""))
                    .container(TextContainer.div)
                    .style("font-size: var(--lumo-font-size-s, .875rem); font-weight: 500;"
                            + " color: var(--lumo-secondary-text-color, #475569); margin-top: var(--lumo-space-s, .5rem);")
                    .build());
        }
        cell.add(element.build());
        if (field.description() != null && !field.description().isBlank()) {
            cell.add(Text.builder()
                    .text(text(field.description(), vars))
                    .container(TextContainer.div)
                    .style("font-size: var(--lumo-font-size-xs, .8rem); color: var(--lumo-secondary-text-color, #64748b);")
                    .build());
        }
        return new Div(null, cell, null, null);
    }

    /**
     * The value an answering component reported with its {@code value-changed} event: {@code detail.value},
     * or the detail itself when it is a plain value. Null when the event carries neither.
     */
    public static String answered(Object event) {
        Object value = event;
        if (event instanceof Map<?, ?> detail) {
            value = detail.get("value");
        }
        if (value == null || value instanceof Map<?, ?> || value instanceof java.util.Collection<?>) {
            return null;
        }
        return String.valueOf(value);
    }

    /**
     * {@code ${name}} replaced by the variable, and the whole escaped for the renderer's interpolation —
     * the whole, once the values are in. Escaped piece by piece, as this once was, the {@code $} an author
     * writes in front of a variable (a dollar amount) and a value starting with a brace met as an
     * interpolation neither piece contained, and the value was evaluated as an expression.
     */
    static String text(String template, Map<String, String> vars) {
        if (template == null) {
            return "";
        }
        var out = new StringBuilder();
        Matcher m = VARIABLE.matcher(template);
        int last = 0;
        while (m.find()) {
            out.append(template, last, m.start());
            out.append(vars.getOrDefault(m.group(1), ""));
            last = m.end();
        }
        out.append(template.substring(last));
        return escapeTemplate(out.toString());
    }

    /** The author's Markdown as written; a variable's value escaped so it reads as text. */
    static String markdown(String template, Map<String, String> vars) {
        if (template == null) {
            return "";
        }
        var out = new StringBuilder();
        Matcher m = VARIABLE.matcher(template);
        int last = 0;
        while (m.find()) {
            out.append(template, last, m.start());
            out.append(escapeMarkdown(vars.getOrDefault(m.group(1), "")));
            last = m.end();
        }
        out.append(template.substring(last));
        return out.toString();
    }

    /** What the renderer reads as a literal: {@code \} doubled, {@code ${} as {@code \${}. */
    public static String escapeTemplate(String s) {
        return s.replace("\\", "\\\\").replace("${", "\\${");
    }

    private static final String MARKDOWN_SPECIALS = "\\`*_{}[]()<>#+-.!|~&\"'";

    static String escapeMarkdown(String s) {
        var out = new StringBuilder(s.length() + 8);
        for (char c : s.toCharArray()) {
            if (c == '\n' || c == '\r') {
                out.append(' ');
            } else {
                if (MARKDOWN_SPECIALS.indexOf(c) >= 0) out.append('\\');
                out.append(c);
            }
        }
        return out.toString();
    }
}
