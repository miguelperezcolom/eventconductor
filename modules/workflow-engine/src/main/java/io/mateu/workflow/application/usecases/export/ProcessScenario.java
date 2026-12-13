package io.mateu.workflow.application.usecases.export;

import java.util.List;

/**
 * A process exported as a test scenario.
 *
 * @param document          the scenario, to write as YAML or JSON
 * @param fileName          a file name for it ({@code <workflow>-<business key>.yaml})
 * @param maskedVariables   the variables whose values were replaced with placeholders
 * @param notes             what the scenario does not replay as it happened, and why (also in its header)
 * @param sensitiveIncluded whether sensitive values were exported in clear
 */
public record ProcessScenario(ScenarioDocument document, String fileName, List<String> maskedVariables,
                              List<String> notes, boolean sensitiveIncluded) {

    public ProcessScenario {
        maskedVariables = List.copyOf(maskedVariables);
        notes = List.copyOf(notes);
    }

    public String toYaml() {
        return document.toYaml();
    }

    public String toJson() {
        return document.toJson();
    }

    /** {@link #fileName()} with the {@code .json} extension. */
    public String jsonFileName() {
        return fileName.replaceFirst("\\.yaml$", ".json");
    }
}
