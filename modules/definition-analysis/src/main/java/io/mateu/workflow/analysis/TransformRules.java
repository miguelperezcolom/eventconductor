package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The structural rules of a {@code TRANSFORM} step, shared by the engine (on import) and the Maven plugin
 * (at build), so both refuse the same definitions with the same words. Whether each template's
 * expressions parse is checked by each side with its own expression engine.
 *
 * <pre>{@code
 * - id: shape
 *   type: TRANSFORM
 *   name: Prepare the summary
 *   set:
 *     total: "${sum(items, i -> i.price * i.qty)}"
 *     title: "Booking ${bookingId}"
 *   unset: [rawResponse]
 * }</pre>
 */
public final class TransformRules {

    /** Names a template already reads as something else, so a variable of that name would be shadowed. */
    public static final Set<String> RESERVED_NAMES = Set.of("process", "step", "now", "businessKey");

    /** A variable name a TRANSFORM may write: a JEXL identifier, so a later template can read it as {@code ${name}}. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private TransformRules() {
    }

    /**
     * @param stepId the step's id
     * @param type   the step's type name (rules about {@code set}/{@code unset} on other types apply too)
     * @param set    the step's {@code set} block as plain values (a map of name → template), or null
     * @param unset  the step's {@code unset} list, or null
     * @param looped whether the step declares {@code forEach} (iterations never write the process)
     */
    public static List<String> violations(String stepId, String type, Object set, Object unset, boolean looped) {
        var violations = new ArrayList<String>();
        var where = "Step '" + stepId + "'";
        if (!"TRANSFORM".equals(type)) {
            if (set != null) {
                violations.add(where + ": set applies only to TRANSFORM steps");
            }
            if (unset != null) {
                violations.add(where + ": unset applies only to TRANSFORM steps");
            }
            return violations;
        }
        if (looped) {
            violations.add(where + ": a TRANSFORM cannot declare forEach (an iteration never writes the"
                    + " process); map over the list inside set instead, e.g. map(items, i -> …)");
        }
        var written = new LinkedHashSet<String>();
        if (set != null) {
            if (!(set instanceof Map<?, ?> map)) {
                violations.add(where + ": set is a map of variable name → template");
            } else {
                map.forEach((name, template) -> {
                    checkName(name, where + " set", violations);
                    written.add(String.valueOf(name));
                    if (template == null) {
                        violations.add(where + ": set." + name + " has no value (write \"\" for an empty text,"
                                + " or list the variable in unset to remove it)");
                    }
                });
            }
        }
        var removed = new LinkedHashSet<String>();
        if (unset != null) {
            if (!(unset instanceof Collection<?> names)) {
                violations.add(where + ": unset is a list of variable names");
            } else {
                for (var name : names) {
                    checkName(name, where + " unset", violations);
                    removed.add(String.valueOf(name));
                }
            }
        }
        var both = new LinkedHashSet<>(written);
        both.retainAll(removed);
        if (!both.isEmpty()) {
            violations.add(where + ": " + String.join(", ", both) + " is both in set and in unset");
        }
        if (written.isEmpty() && removed.isEmpty()) {
            violations.add(where + ": a TRANSFORM must set or unset at least one variable");
        }
        return violations;
    }

    private static void checkName(Object name, String where, List<String> violations) {
        var text = name == null ? "" : String.valueOf(name);
        if (!NAME.matcher(text).matches()) {
            violations.add(where + ": '" + text + "' is not a variable name (letters, digits and _, not starting"
                    + " with a digit)");
        } else if (text.startsWith("__")) {
            violations.add(where + ": '" + text + "' starts with __, which is reserved for the engine's own variables");
        } else if (RESERVED_NAMES.contains(text)) {
            violations.add(where + ": '" + text + "' is a name every template already reads ("
                    + String.join(", ", RESERVED_NAMES.stream().sorted().toList()) + ")");
        }
    }
}
