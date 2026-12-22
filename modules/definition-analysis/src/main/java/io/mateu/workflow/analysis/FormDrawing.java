package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * How a form looks, when a {@code <name>.ui.yaml} is next to its {@code <name>.form.yaml}. A
 * {@code .ui.yaml} is any Mateu UI — a page, an app, a form of its own — and most have nothing to do with
 * a form here; the one with a form's name arranges it. A {@code .form.yaml} only ever defines a form: it
 * says what is asked, the drawing where each thing goes.
 *
 * <p>Read into an arrangement of our own rather than handed to the renderer. A page can carry anything
 * Mateu has — a component that loads a module, a listing that calls an API, a button — and a form's
 * author is not trusted with that ({@code forms.web-components} exists for it). So the containers are
 * a closed list, a field is only a reference to one of the form's, and whatever else it says about the
 * field (its label, whether it is required) is for the editor's canvas: the form decides.
 */
public final class FormDrawing {

    private static final List<String> SUFFIXES = List.of(".ui.yaml", ".ui.yml");
    /** The names of a form's file, what its drawing is called after. */
    private static final List<String> FORM_SUFFIXES =
            List.of(".form.yaml", ".form.yml", ".ecform", ".json", ".yaml", ".yml");
    /** Containers of several things, one after another. */
    private static final Set<String> LISTS =
            Set.of("VerticalLayout", "HorizontalLayout", "FormLayout", "FormRow", "FormSection", "FormSubSection", "Card",
                    "Tab", "AccordionPanel", "Details");
    private static final int MAX_DEPTH = 20;

    /**
     * One piece of the arrangement.
     *
     * @param type    a container's, or {@code field}, {@code Text}, {@code Separator}
     * @param id      the form's entry, on a {@code field}
     * @param text    the title of a container, or what a {@code Text} says
     * @param columns how many, on a {@code FormLayout}
     */
    public record Node(String type, String id, String text, Integer columns, List<Node> content) {
        public Node {
            content = content == null ? List.of() : List.copyOf(content);
        }
    }

    private final Set<String> fields;
    private final Set<String> placed = new HashSet<>();
    private final List<String> problems = new ArrayList<>();

    private FormDrawing(Collection<String> fields) {
        this.fields = Set.copyOf(fields);
    }

    /** Whether a file is a Mateu UI, and so no definition, by its name. */
    public static boolean isDrawing(String fileName) {
        var name = fileName.toLowerCase();
        return SUFFIXES.stream().anyMatch(name::endsWith);
    }

    /** Whether a file says it is a form by its name: then it must be one. */
    public static boolean isForm(String fileName) {
        var name = fileName.toLowerCase();
        return name.endsWith(".form.yaml") || name.endsWith(".form.yml") || name.endsWith(".ecform");
    }

    /** The names the drawing of a form's file can have. */
    public static List<String> namesFor(String formFileName) {
        var lower = formFileName.toLowerCase();
        return FORM_SUFFIXES.stream().filter(lower::endsWith).findFirst()
                .map(suffix -> formFileName.substring(0, formFileName.length() - suffix.length()))
                .map(base -> SUFFIXES.stream().map(suffix -> base + suffix).toList())
                .orElse(List.of());
    }

    /**
     * The arrangement a drawing describes.
     *
     * @param page   the file as read: a Mateu page, with its tree under {@code layout:} or at the root —
     *               Mateu's editor writes a page that says nothing else the second way
     * @param fields the ids of the form's entries
     * @throws IllegalArgumentException saying everything in it a form cannot show
     */
    public static Node read(Map<?, ?> page, Collection<String> fields) {
        var drawing = new FormDrawing(fields);
        Node root = null;
        if (page != null && page.get("layout") instanceof Map<?, ?> layout) {
            root = drawing.node(layout, 0);
        } else if (page != null && page.get("type") != null) {
            root = drawing.node(page, 0);
        } else {
            drawing.problems.add("it has no 'layout'");
        }
        if (!drawing.problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", drawing.problems));
        }
        return root;
    }

    private Node node(Map<?, ?> source, int depth) {
        var type = String.valueOf(source.get("type"));
        if (depth > MAX_DEPTH) {
            problems.add("it nests more than " + MAX_DEPTH + " levels");
            return null;
        }
        if (type.equals("FormField")) {
            var id = source.get("id") == null ? "" : source.get("id").toString();
            if (!fields.contains(id)) {
                problems.add("it places the field '" + id + "', which the form does not have");
            } else if (!placed.add(id)) {
                problems.add("it places the field '" + id + "' twice");
            }
            return new Node("field", id, null, null, null);
        }
        if (type.equals("Text")) {
            return new Node(type, null, text(source.get("text")), null, null);
        }
        if (type.equals("Separator")) {
            return new Node(type, null, null, null, null);
        }
        var children = new ArrayList<Node>();
        var parts = switch (type) {
            case "TabLayout" -> source.get("tabs");
            case "AccordionLayout" -> source.get("panels");
            default -> source.get("content");
        };
        var each = type.equals("TabLayout") ? "Tab" : type.equals("AccordionLayout") ? "AccordionPanel" : null;
        if (each == null && !LISTS.contains(type)) {
            problems.add("a form cannot show a '" + type + "': it arranges its own fields in "
                    + "VerticalLayout, HorizontalLayout, FormLayout, FormRow, FormSection, FormSubSection, Card, TabLayout, "
                    + "AccordionLayout and Details, with Text and Separator between them");
            return null;
        }
        for (var part : parts instanceof List<?> list ? list : parts == null ? List.of() : List.of(parts)) {
            if (!(part instanceof Map<?, ?> map)) {
                problems.add("'" + part + "' inside a " + type + " is not a component");
                continue;
            }
            Node child;
            if (each != null) {
                // a tab may leave its type out: it cannot be anything else
                var typed = new java.util.HashMap<Object, Object>(map);
                typed.put("type", each);
                child = node(typed, depth + 1);
            } else {
                child = node(map, depth + 1);
            }
            if (child != null) children.add(child);
        }
        var title = switch (type) {
            case "FormSection", "FormSubSection", "Card" -> source.get("title");
            case "Tab", "AccordionPanel" -> source.get("label");
            case "Details" -> source.get("summary");
            default -> null;
        };
        return new Node(type, null, text(title), source.get("maxColumns") instanceof Number n && n.intValue() > 0 ? n.intValue() : null,
                children);
    }

    /** A title is written as it is or as a {@code Text}. */
    private static String text(Object value) {
        if (value instanceof Map<?, ?> component) {
            return text(component.get("text"));
        }
        return value == null || value instanceof Collection<?> ? null : value.toString();
    }
}
