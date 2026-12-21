package io.mateu.workflow.analysis;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The rules of a definition's sensitive variables — the variables whose values the engine stores and
 * transports only encrypted, masks in the console, REST and MCP, and keeps out of search attributes and
 * LLM prompts — shared as code by the engine and the Maven plugin, so a declaration the build accepts is
 * one the engine protects.
 *
 * <pre>
 * sensitiveVariables: [cardNumber, "patient.*"]
 * steps:
 *   - id: tokenize
 *     outputVariables: [pan, cvv]
 *     sensitiveOutputs: true        # this step's outputVariables are sensitive too
 * </pre>
 *
 * <ul>
 *   <li>A pattern is a variable name, or a glob: {@code *} matches any run of characters (dots
 *       included), {@code ?} exactly one. {@code patient.*} also matches {@code patient} itself — the
 *       variable whose value holds those fields. Matching is case-sensitive, as variable names are.</li>
 *   <li>At most {@value #MAX_PATTERNS} patterns of at most {@value #MAX_PATTERN_LENGTH} characters, each
 *       once.</li>
 *   <li>A step's {@code sensitiveOutputs: true} needs {@code outputVariables} to protect.</li>
 *   <li>A search attribute may not read a sensitive variable (an index of plaintext would be a leak), an
 *       LLM_CALL may not put one in its prompt unless it opts in with
 *       {@code llm.allowSensitiveVariables: true}, and an AGENT may not put one in its {@code taskPrompt} or
 *       {@code input} unless it opts in with {@code agent.allowSensitiveVariables: true}.</li>
 * </ul>
 */
public final class SensitiveVariableRules {

    /** How many patterns one definition may declare. */
    public static final int MAX_PATTERNS = 100;

    /** The longest pattern. */
    public static final int MAX_PATTERN_LENGTH = 128;

    /** What every masked value reads as, wherever it is shown. */
    public static final String MASK = "••••";

    private static final Pattern PATTERN = Pattern.compile("[A-Za-z_$*?][A-Za-z0-9_$.*?\\-]*");

    /** A dotted identifier path in an expression: {@code patient.address.city}. */
    private static final Pattern PATH = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    /** A string literal in an expression, removed before looking for identifiers. */
    private static final Pattern STRING_LITERAL = Pattern.compile("'(?:\\\\.|[^'\\\\])*'|\"(?:\\\\.|[^\"\\\\])*\"");

    private SensitiveVariableRules() {
    }

    /** Problems with a {@code sensitiveVariables} list; empty when it is fine (or absent). */
    public static List<String> violations(Collection<?> patterns, String where) {
        var problems = new ArrayList<String>();
        if (patterns == null) {
            return problems;
        }
        var label = where == null ? "sensitiveVariables" : where;
        if (patterns.size() > MAX_PATTERNS) {
            problems.add(label + ": at most " + MAX_PATTERNS + " patterns may be declared, found " + patterns.size());
        }
        var seen = new HashSet<String>();
        for (var raw : patterns) {
            if (!(raw instanceof String pattern) || pattern.isBlank()) {
                problems.add(label + ": every entry must be a variable name or a glob");
                continue;
            }
            var trimmed = pattern.trim();
            if (trimmed.length() > MAX_PATTERN_LENGTH) {
                problems.add(label + ": '" + abbreviate(trimmed) + "' is longer than " + MAX_PATTERN_LENGTH + " characters");
            } else if (!PATTERN.matcher(trimmed).matches()) {
                problems.add(label + ": '" + trimmed + "' is not a variable name or a glob (letters, digits, _ $ . - and the wildcards * ?)");
            } else if (!seen.add(trimmed)) {
                problems.add(label + ": '" + trimmed + "' is declared more than once");
            }
        }
        return problems;
    }

    /** Problems with a step's {@code sensitiveOutputs} flag. */
    public static List<String> stepViolations(Boolean sensitiveOutputs, Collection<String> outputVariables, String where) {
        return stepViolations(sensitiveOutputs, outputVariables, null, where);
    }

    /**
     * Problems with a step's {@code sensitiveOutputs} flag, for a step that may name its outputs with
     * {@code outputVariables} or with the keys of an {@code output} mapping.
     */
    public static List<String> stepViolations(Boolean sensitiveOutputs, Collection<String> outputVariables,
                                              Collection<String> outputKeys, String where) {
        if (Boolean.TRUE.equals(sensitiveOutputs) && (outputVariables == null || outputVariables.isEmpty())
                && (outputKeys == null || outputKeys.isEmpty())) {
            return List.of(where + ": sensitiveOutputs is true but the step declares no outputVariables (or output) to protect");
        }
        return List.of();
    }

    /** The names a step's outputs are written under: its {@code outputVariables} plus the keys of its {@code output}. */
    public static List<String> stepOutputNames(Collection<String> outputVariables, Object output) {
        var names = new ArrayList<String>();
        if (outputVariables != null) {
            names.addAll(outputVariables);
        }
        if (output instanceof Map<?, ?> map) {
            map.keySet().forEach(key -> names.add(String.valueOf(key)));
        }
        return names;
    }

    /**
     * Every pattern a definition protects: its {@code sensitiveVariables} plus the {@code outputVariables}
     * of each step that says {@code sensitiveOutputs: true}. Trimmed, in order, each once.
     */
    public static List<String> effectivePatterns(Collection<String> sensitiveVariables,
                                                 Collection<? extends Collection<String>> sensitiveStepOutputs) {
        var all = new LinkedHashSet<String>();
        if (sensitiveVariables != null) {
            sensitiveVariables.stream().filter(p -> p != null && !p.isBlank()).map(String::trim).forEach(all::add);
        }
        if (sensitiveStepOutputs != null) {
            for (var outputs : sensitiveStepOutputs) {
                if (outputs != null) {
                    outputs.stream().filter(p -> p != null && !p.isBlank()).map(String::trim).forEach(all::add);
                }
            }
        }
        return List.copyOf(all);
    }

    /** The name a forEach hands each item to its iteration under when it declares none. */
    private static final String DEFAULT_FOR_EACH_ITEM = "item";

    /**
     * {@code patterns} plus the item variable of every forEach that iterates over something they protect.
     * Sealing goes by name, and a forEach copies each element of its list to the iteration under another one
     * ({@code as}, {@code item} by default): a list that is sensitive would otherwise be written in clear, one
     * element per iteration. Each entry of {@code forEaches} is {@code [items, as]}.
     */
    public static List<String> withForEachItems(List<String> patterns, Collection<String[]> forEaches) {
        if (patterns == null || patterns.isEmpty() || forEaches == null || forEaches.isEmpty()) {
            return patterns == null ? List.of() : patterns;
        }
        var all = new LinkedHashSet<>(patterns);
        var sensitive = matcher(patterns);
        for (var forEach : forEaches) {
            if (forEach == null || forEach.length == 0 || forEach[0] == null) {
                continue;
            }
            if (!sensitiveReferences(forEach[0], sensitive).isEmpty()) {
                var as = forEach.length < 2 || forEach[1] == null || forEach[1].isBlank()
                        ? DEFAULT_FOR_EACH_ITEM : forEach[1].trim();
                all.add(as);
                all.add(as + ".*");
            }
        }
        return List.copyOf(all);
    }

    /**
     * The effective patterns of a definition in its generic (parsed JSON/YAML) form: {@code sensitiveVariables}
     * plus the {@code outputVariables} (and {@code output} keys) of each step with {@code sensitiveOutputs: true}.
     */
    public static List<String> patternsOf(Map<?, ?> definition) {
        if (definition == null) {
            return List.of();
        }
        var declared = new ArrayList<String>();
        if (definition.get("sensitiveVariables") instanceof Collection<?> list) {
            list.stream().filter(String.class::isInstance).map(String.class::cast).forEach(declared::add);
        }
        var outputs = new ArrayList<List<String>>();
        var forEaches = new ArrayList<String[]>();
        if (definition.get("steps") instanceof Collection<?> steps) {
            for (var step : steps) {
                if (step instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("sensitiveOutputs"))) {
                    var names = map.get("outputVariables") instanceof Collection<?> list
                            ? list.stream().filter(String.class::isInstance).map(String.class::cast).toList()
                            : List.<String>of();
                    outputs.add(stepOutputNames(names, map.get("output")));
                }
                if (step instanceof Map<?, ?> map && map.get("forEach") instanceof Map<?, ?> forEach
                        && forEach.get("items") instanceof String items) {
                    forEaches.add(new String[] {items, forEach.get("as") instanceof String as ? as : null});
                }
            }
        }
        return withForEachItems(effectivePatterns(declared, outputs), forEaches);
    }

    /** A matcher over the patterns; matches nothing when there are none. */
    public static Predicate<String> matcher(Collection<String> patterns) {
        if (patterns == null || patterns.isEmpty()) {
            return name -> false;
        }
        var exact = new HashSet<String>();
        var globs = new ArrayList<String>();
        for (var pattern : patterns) {
            if (pattern == null || pattern.isBlank()) {
                continue;
            }
            var trimmed = pattern.trim();
            if (trimmed.indexOf('*') < 0 && trimmed.indexOf('?') < 0) {
                exact.add(trimmed);
            } else {
                globs.add(trimmed);
                if (trimmed.endsWith(".*") && trimmed.length() > 2) {
                    // patient.* protects patient itself: the variable holding those fields.
                    var root = trimmed.substring(0, trimmed.length() - 2);
                    if (root.indexOf('*') < 0 && root.indexOf('?') < 0) {
                        exact.add(root);
                    } else {
                        globs.add(root);
                    }
                }
            }
        }
        if (globs.isEmpty()) {
            return name -> name != null && exact.contains(name);
        }
        return name -> name != null && (exact.contains(name) || globs.stream().anyMatch(g -> Globs.matches(g, name, true)));
    }

    /** Whether {@code name} matches the single {@code pattern}. */
    public static boolean matches(String pattern, String name) {
        return matcher(List.of(pattern)).test(name);
    }

    /**
     * The variables an expression reads that the matcher calls sensitive: every dotted identifier path in
     * it, and each of its prefixes ({@code patient.ssn} is read through {@code patient}). String literals
     * are not identifiers. Best effort — a name built at runtime ({@code vars[name]}) is not seen.
     */
    public static Set<String> sensitiveReferences(String expression, Predicate<String> sensitive) {
        var found = new LinkedHashSet<String>();
        if (expression == null || expression.isBlank()) {
            return found;
        }
        var stripped = STRING_LITERAL.matcher(expression).replaceAll(" ");
        Matcher matcher = PATH.matcher(stripped);
        while (matcher.find()) {
            // A method call or a member after a closing bracket (x[0].y) is not a variable path.
            if (matcher.start() > 0 && stripped.charAt(matcher.start() - 1) == '.') {
                continue;
            }
            var path = matcher.group();
            var prefix = new StringBuilder();
            for (var part : path.split("\\.")) {
                if (!prefix.isEmpty()) {
                    prefix.append('.');
                }
                prefix.append(part);
                var candidate = prefix.toString();
                if (sensitive.test(candidate)) {
                    found.add(candidate);
                    break;
                }
            }
        }
        return found;
    }

    /**
     * The search attributes that read a sensitive variable — refused: an index is plaintext by
     * definition, and an index over ciphertext could find nothing.
     */
    public static List<String> searchAttributeViolations(Map<String, ?> searchAttributes, Predicate<String> sensitive) {
        var problems = new ArrayList<String>();
        if (searchAttributes == null || searchAttributes.isEmpty()) {
            return problems;
        }
        for (var declaration : SearchAttributeRules.declarations(searchAttributes)) {
            var read = templateReferences(declaration.value(), sensitive);
            if (!read.isEmpty()) {
                problems.add("searchAttributes." + declaration.name() + " reads the sensitive variable(s) "
                        + String.join(", ", read) + ": a sensitive variable cannot be a search attribute");
            }
        }
        return problems;
    }

    /**
     * An LLM_CALL whose prompt or system message reads a sensitive variable, refused unless the step
     * opts in with {@code llm.allowSensitiveVariables: true}.
     */
    public static List<String> llmViolations(Map<?, ?> llm, Predicate<String> sensitive, String where) {
        if (llm == null || Boolean.TRUE.equals(llm.get("allowSensitiveVariables"))) {
            return List.of();
        }
        var read = new LinkedHashSet<String>();
        for (var key : List.of("system", "prompt")) {
            if (llm.get(key) instanceof String template) {
                read.addAll(templateReferences(template, sensitive));
            }
        }
        if (read.isEmpty()) {
            return List.of();
        }
        return List.of(where + ": the prompt reads the sensitive variable(s) " + String.join(", ", read)
                + "; an LLM_CALL only receives sensitive values with llm.allowSensitiveVariables: true");
    }

    /**
     * An AGENT step whose {@code taskPrompt} or {@code input} reads a sensitive variable, refused unless the step
     * opts in with {@code agent.allowSensitiveVariables: true}. The input is a template of any shape: every
     * string in it, at any depth, is read as a template. What the agent receives leaves the engine for the agent
     * runtime and, through it, a model and its tools — the same reason an LLM_CALL needs the opt-in.
     */
    public static List<String> agentViolations(Map<?, ?> agent, Predicate<String> sensitive, String where) {
        if (agent == null || Boolean.TRUE.equals(agent.get("allowSensitiveVariables"))) {
            return List.of();
        }
        var read = new LinkedHashSet<String>();
        if (agent.get("taskPrompt") instanceof String template) {
            read.addAll(templateReferences(template, sensitive));
        }
        collectTemplateReferences(agent.get("input"), sensitive, read);
        if (read.isEmpty()) {
            return List.of();
        }
        return List.of(where + ": the agent's taskPrompt or input reads the sensitive variable(s) " + String.join(", ", read)
                + "; an AGENT only receives sensitive values with agent.allowSensitiveVariables: true");
    }

    private static void collectTemplateReferences(Object value, Predicate<String> sensitive, Set<String> found) {
        if (value instanceof String template) {
            found.addAll(templateReferences(template, sensitive));
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(child -> collectTemplateReferences(child, sensitive, found));
        } else if (value instanceof Collection<?> list) {
            list.forEach(child -> collectTemplateReferences(child, sensitive, found));
        }
    }

    /**
     * A key computed from the process — a message correlation key, a lock key, a process lock key — that
     * reads a sensitive variable: refused, like a search attribute. A key is stored in clear and looked up
     * by equality (the step's awaiting key, the lock row, the event receipt), so it would be the sensitive
     * value at rest under another name. {@code key} is a JEXL expression or a {@code ${…}} template.
     */
    public static List<String> keyViolations(String key, Predicate<String> sensitive, String where) {
        if (key == null || key.isBlank()) {
            return List.of();
        }
        var read = TemplateSyntax.isTemplate(key) ? templateReferences(key, sensitive) : sensitiveReferences(key, sensitive);
        if (read.isEmpty()) {
            return List.of();
        }
        return List.of(where + " reads the sensitive variable(s) " + String.join(", ", read)
                + ": a correlation or lock key is stored in clear, so it cannot be computed from a sensitive variable");
    }

    /** The sensitive variables a template's expressions read; empty for a malformed template. */
    public static Set<String> templateReferences(String template, Predicate<String> sensitive) {
        var found = new LinkedHashSet<String>();
        if (template == null || !TemplateSyntax.isTemplate(template)) {
            return found;
        }
        try {
            for (var segment : TemplateSyntax.parse(template)) {
                if (segment.expression()) {
                    found.addAll(sensitiveReferences(segment.text(), sensitive));
                }
            }
        } catch (TemplateSyntax.TemplateSyntaxException e) {
            // Reported by the template checks; nothing to add here.
        }
        return found;
    }

    private static String abbreviate(String text) {
        return text.length() <= 40 ? text : text.substring(0, 40) + "…";
    }
}
