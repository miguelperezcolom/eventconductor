package io.mateu.workflow.infra.in.ui;

/**
 * A page an optional module adds to the engine's console, as a Spring bean.
 *
 * <p>The menus of the engine are fields, and a module cannot add a field to a class it does not own.
 * So a module declares the page on a small class of its own ({@code holder}, a field named
 * {@code field} typed with the page), and publishes one of these: the engine's menus list it in its
 * {@code group}, as a link to that field. The route is {@code /<group>/<field>} under the menu that
 * shows it, and the page is created the way Mateu creates any page — a bean if there is one.
 *
 * <p>Only {@value #INTEGRATIONS} exists as a group today: it is the iPaaS layer's (credentials,
 * OAuth2 apps, connectors, polling triggers), and it is absent from the menu when no module
 * contributes to it, so an engine without that layer shows exactly what it showed before.
 *
 * @param group the menu group, e.g. {@value #INTEGRATIONS}
 * @param order position in the group, ascending
 * @param label the menu label
 * @param holder the class declaring the page field
 * @param field the name of that field; also the last segment of the route
 */
public record ConsoleMenuEntry(String group, int order, String label, Class<?> holder, String field) {

    public static final String INTEGRATIONS = "integrations";

    public ConsoleMenuEntry {
        if (group == null || group.isBlank()) throw new IllegalArgumentException("group is required");
        if (label == null || label.isBlank()) throw new IllegalArgumentException("label is required");
        if (holder == null) throw new IllegalArgumentException("holder is required");
        if (field == null || field.isBlank()) throw new IllegalArgumentException("field is required");
    }

    public static ConsoleMenuEntry integration(int order, String label, Class<?> holder, String field) {
        return new ConsoleMenuEntry(INTEGRATIONS, order, label, holder, field);
    }
}
