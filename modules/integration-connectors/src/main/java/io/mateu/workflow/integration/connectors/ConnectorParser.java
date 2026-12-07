package io.mateu.workflow.integration.connectors;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.analysis.ConnectorRules;
import io.mateu.workflow.template.Templates;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads an {@code .ecconnector} file (YAML, or JSON — which is YAML too) into a {@link Connector}: the shared
 * structural rules ({@link ConnectorRules}, the same the Maven plugin applies), then every template and
 * expression in it must parse. A connector with any problem is refused whole.
 */
public final class ConnectorParser {

    private static final ObjectMapper YAML = YAMLMapper.builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    /** The connector in {@code text}; {@code location} names it in messages. */
    public static Connector parse(String text, String location) {
        Map<?, ?> document;
        try {
            var tree = YAML.readValue(text, Object.class);
            if (!(tree instanceof Map<?, ?> map)) {
                throw new ConnectorException(location, List.of("is not a connector (a YAML map with id, version,"
                        + " baseUrl and operations)."));
            }
            document = map;
        } catch (IOException e) {
            throw new ConnectorException(location, List.of("does not parse: " + e.getMessage()));
        }
        var problems = new ArrayList<>(ConnectorRules.documentProblems(document, "connector"));
        if (problems.isEmpty()) {
            problems.addAll(templateProblems(document));
        }
        if (!problems.isEmpty()) {
            throw new ConnectorException(location, problems);
        }
        return YAML.convertValue(document, Connector.class).withSource(location);
    }

    private static List<String> templateProblems(Map<?, ?> document) {
        var problems = new ArrayList<String>();
        if (document.get("baseUrl") != null) {
            problems.addAll(Templates.problems(document.get("baseUrl"), "connector baseUrl"));
        }
        if (!(document.get("operations") instanceof Map<?, ?> operations)) {
            return problems;
        }
        operations.forEach((name, value) -> {
            if (!(value instanceof Map<?, ?> operation)) {
                return;
            }
            var where = "connector operation '" + name + "'";
            for (var field : List.of("path", "query", "headers", "body", "bodyTemplate")) {
                if (operation.get(field) != null) {
                    problems.addAll(Templates.problems(operation.get(field), where + " " + field));
                }
            }
            if (operation.get("output") instanceof Map<?, ?> outputs) {
                outputs.forEach((output, spec) -> {
                    if (spec instanceof Map<?, ?> outputSpec && outputSpec.get("from") != null) {
                        problems.addAll(Templates.expressionProblems(String.valueOf(outputSpec.get("from")),
                                where + " output '" + output + "'"));
                    }
                });
            }
            if (operation.get("errorWhen") != null) {
                problems.addAll(Templates.expressionProblems(String.valueOf(operation.get("errorWhen")), where + " errorWhen"));
            }
            if (operation.get("errors") instanceof Map<?, ?> errors) {
                errors.forEach((error, rule) -> {
                    if (rule instanceof Map<?, ?> ruleMap && ruleMap.get("when") != null) {
                        problems.addAll(Templates.expressionProblems(String.valueOf(ruleMap.get("when")),
                                where + " errors." + error + ".when"));
                    }
                });
            }
        });
        return problems;
    }

    private ConnectorParser() {
    }
}
