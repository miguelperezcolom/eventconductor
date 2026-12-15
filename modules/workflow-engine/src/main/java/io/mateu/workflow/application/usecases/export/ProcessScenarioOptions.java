package io.mateu.workflow.application.usecases.export;

import java.util.List;
import java.util.Locale;

/**
 * How a process is exported as a test scenario ({@link ExportProcessScenario}).
 *
 * @param includeSensitive the values of the definition's sensitive variables in clear instead of placeholders — only
 *                         for a caller holding a reveal role ({@code workflow.security.sensitive.reveal-roles}), with a
 *                         {@code reason}; audited in the process's log
 * @param reason           why the sensitive values are needed (required with {@code includeSensitive})
 * @param mask             more variables to replace with placeholders, by name or glob ({@code card*}, {@code *Token}),
 *                         whatever {@code includeSensitive} says
 * @param expectVariables  which final variables the scenario's {@code expect} asserts
 * @param variables        exactly these final variables instead (overrides {@code expectVariables} when not empty)
 * @param stubRules        answer RULE steps with what they returned instead of letting the rules run in the test
 */
public record ProcessScenarioOptions(boolean includeSensitive, String reason, List<String> mask,
                                     ExpectVariables expectVariables, List<String> variables, boolean stubRules) {

    /** At most this many variables are asserted by {@link ExpectVariables#CHANGED}. */
    public static final int MAX_CHANGED_VARIABLES = 25;

    /** Which final variables {@code expect.variables} asserts. */
    public enum ExpectVariables {
        /** None. */
        NONE,
        /** The ones the process wrote — new or changed since the start — up to {@value #MAX_CHANGED_VARIABLES} (the default). */
        CHANGED,
        /** All of them. */
        ALL;

        /** {@code changed}, {@code ALL} …; null or blank is the default. */
        public static ExpectVariables of(String value) {
            if (value == null || value.isBlank()) {
                return CHANGED;
            }
            try {
                return valueOf(value.strip().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("expectVariables must be one of none, changed, all — not '" + value + "'");
            }
        }
    }

    public ProcessScenarioOptions {
        mask = mask == null ? List.of() : mask.stream().filter(p -> p != null && !p.isBlank()).map(String::strip).toList();
        variables = variables == null ? List.of()
                : variables.stream().filter(v -> v != null && !v.isBlank()).map(String::strip).toList();
        expectVariables = expectVariables == null ? ExpectVariables.CHANGED : expectVariables;
    }

    /** The defaults: placeholders for sensitive values, the changed variables asserted, rules run for real. */
    public static ProcessScenarioOptions defaults() {
        return new ProcessScenarioOptions(false, null, List.of(), ExpectVariables.CHANGED, List.of(), false);
    }

    /** Comma-separated values (a query parameter, a tool argument) as a list. */
    public static List<String> list(String commaSeparated) {
        if (commaSeparated == null || commaSeparated.isBlank()) {
            return List.of();
        }
        return List.of(commaSeparated.split(",")).stream().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }
}
