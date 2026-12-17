package io.mateu.workflow.infra.in.ui;

import io.mateu.uidl.data.Element;
import io.mateu.uidl.data.Image;
import io.mateu.uidl.data.Markdown;
import io.mateu.uidl.data.Notice;
import io.mateu.uidl.data.Separator;
import io.mateu.uidl.data.Text;
import io.mateu.uidl.data.TextContainer;
import io.mateu.uidl.fluent.Component;
import io.mateu.workflow.crypto.VariableEnvelope;
import io.mateu.workflow.domain.Field;
import io.mateu.workflow.domain.FormElement;
import io.mateu.workflow.domain.FormExecution;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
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
 * </ul>
 */
public final class FormDisplay {

    private static final Pattern VARIABLE = Pattern.compile("\\$\\{\\s*([A-Za-z_][A-Za-z0-9_.-]*)\\s*}");
    private static final Pattern TAG = Pattern.compile("^[a-z][a-z0-9._]*-[a-z0-9._-]*$");
    private static final Pattern MODULE_URL = Pattern.compile("^(/(?!/)|https://)[^\\s\"'<>]*$");
    private static final Pattern ATTRIBUTE = Pattern.compile("^[a-z][a-z0-9-]*$");
    private static final java.util.Set<String> REFUSED_ATTRIBUTES = java.util.Set.of(
            "import", "src", "srcset", "href", "srcdoc", "formaction", "action", "style", "is", "slot");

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
            case image -> Image.builder()
                    .src(escapeTemplate(field.src() == null ? "" : field.src()))
                    .alt(field.label() == null ? "" : escapeTemplate(field.label()))
                    .style("max-width: 100%;")
                    .build();
            case component -> webComponent(field, vars, webComponents == null ? Map.of() : webComponents);
        });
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

    private static Component webComponent(Field field, Map<String, String> vars, Map<String, String> registry) {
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
        return Element.builder()
                .name(tag)
                .attributes(attributes)
                .content("")
                .html(false)
                .build();
    }

    /** {@code ${name}} replaced by the variable, and the whole escaped for the renderer's interpolation. */
    static String text(String template, Map<String, String> vars) {
        if (template == null) {
            return "";
        }
        var out = new StringBuilder();
        Matcher m = VARIABLE.matcher(template);
        int last = 0;
        while (m.find()) {
            out.append(escapeTemplate(template.substring(last, m.start())));
            out.append(escapeTemplate(vars.getOrDefault(m.group(1), "")));
            last = m.end();
        }
        out.append(escapeTemplate(template.substring(last)));
        return out.toString();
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
    static String escapeTemplate(String s) {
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
