package io.mateu.workflow.security;

import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Who sees what, by namespace. A workflow definition may declare a {@code namespace}; its processes and their human
 * tasks carry it. With isolation on, a caller sees a namespace only when it holds the role or scope
 * {@code namespace:<name>}, or {@code namespace:*} for all of them. What declares no namespace is global: everyone
 * sees it. The engine acting for itself ({@link AuthorizationContext#SYSTEM}) sees everything.
 *
 * <p>With isolation off (the default) namespaces only organise and filter: everyone sees everything.
 *
 * <p>Pure and in {@code shared}, like {@link FlowAuthorizationService}: the workflow engine and the forms engine must
 * give the same answer.
 */
public record NamespacePolicy(boolean enabled) {

    public static final NamespacePolicy DISABLED = new NamespacePolicy(false);

    /** The role or scope that grants a namespace: {@code namespace:<name>}. */
    public static final String GRANT_PREFIX = "namespace:";
    /** The role or scope that grants every namespace. */
    public static final String ALL = GRANT_PREFIX + "*";

    /** A namespace name: lower case letters, digits, '.', '_' and '-', starting with a letter or a digit. */
    public static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,62}$");

    public static boolean isValidName(String namespace) {
        return namespace != null && NAME.matcher(namespace).matches();
    }

    /** Blank → null (no namespace: global). */
    public static String normalise(String namespace) {
        return namespace == null || namespace.isBlank() ? null : namespace.trim();
    }

    /** Whether the caller may see (and so act on) something in this namespace. */
    public boolean canSee(AuthorizationContext caller, String namespace) {
        var ns = normalise(namespace);
        if (!enabled || ns == null || AuthorizationContext.isSystem(caller)) return true;
        if (caller == null) return false;
        var held = grants(caller);
        return held.contains(ALL) || held.contains(GRANT_PREFIX + ns);
    }

    /**
     * The namespaces a caller may see, for filtering a list: empty means all of them (isolation off, the system, or a
     * {@code namespace:*} holder); otherwise exactly these, plus — always — what has no namespace.
     */
    public Optional<Set<String>> visibleNamespaces(AuthorizationContext caller) {
        if (!enabled || AuthorizationContext.isSystem(caller)) return Optional.empty();
        if (caller == null) return Optional.of(Set.of());
        var held = grants(caller);
        if (held.contains(ALL)) return Optional.empty();
        var visible = new LinkedHashSet<String>();
        for (var grant : held) {
            if (grant.startsWith(GRANT_PREFIX) && grant.length() > GRANT_PREFIX.length()) {
                visible.add(grant.substring(GRANT_PREFIX.length()));
            }
        }
        return Optional.of(Set.copyOf(visible));
    }

    /**
     * Whether something in {@code namespace} passes both the caller's visibility and an optional filter the caller asked
     * for ({@code requested}, null for none). The filter matches the namespace exactly; {@code "-"} asks for what has
     * no namespace.
     */
    public boolean matches(AuthorizationContext caller, String namespace, String requested) {
        if (!canSee(caller, namespace)) return false;
        var wanted = normalise(requested);
        if (wanted == null) return true;
        var ns = normalise(namespace);
        return NO_NAMESPACE.equals(wanted) ? ns == null : wanted.equals(ns);
    }

    /** The filter value that asks for what has no namespace. */
    public static final String NO_NAMESPACE = "-";

    private static Set<String> grants(AuthorizationContext caller) {
        var held = new LinkedHashSet<String>(caller.roles());
        held.addAll(caller.scopes());
        return held;
    }
}
