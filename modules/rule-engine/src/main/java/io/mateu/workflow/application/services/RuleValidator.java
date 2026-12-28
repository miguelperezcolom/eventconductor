package io.mateu.workflow.application.services;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import io.mateu.workflow.analysis.DefinitionSchemas;
import io.mateu.workflow.domain.Rule;
import io.mateu.workflow.domain.RuleType;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Validates a {@link Rule} against {@code rule-schema.json} plus the semantic
 * checks a schema cannot express: row arity against inputs/outputs and JEXL
 * parseability of every expression.
 *
 * <p>Throws {@link RuleValidationException} if any violation is found.
 */
@Service
@Slf4j
public class RuleValidator {

    private static final String SCHEMA_RESOURCE = "rule-schema.json";
    private static final Pattern COMPARISON = Pattern.compile("(>=|<=|!=|==|>|<)\\s*(.*)");
    private static final Pattern VARIABLE = Pattern.compile("[\\p{L}_$][\\p{L}\\p{N}_$]*(\\.[\\p{L}_$][\\p{L}\\p{N}_$]*)*");
    private static final Pattern UNQUOTED_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}\\S*");
    private static final Set<String> WORDS_OF_THE_LANGUAGE = Set.of("true", "false", "null");

    private final ObjectMapper objectMapper = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private final RuleExpressionEvaluator expressionEvaluator = new RuleExpressionEvaluator();
    private final CellConditionCompiler cellConditionCompiler = new CellConditionCompiler();
    private Schema schema;

    @PostConstruct
    public void init() throws IOException {
        schema();
    }

    /**
     * The compiled schema, loaded on first use — so a validator reached before Spring has
     * post-constructed it validates against the schema instead of throwing a
     * {@link NullPointerException} that would read like "this rule is fine". The eager call above
     * still means a broken schema resource fails at startup rather than at the first import.
     */
    private synchronized Schema schema() throws IOException {
        if (schema == null) {
            try (var stream = new ClassPathResource(SCHEMA_RESOURCE).getInputStream()) {
                schema = DefinitionSchemas.registry().getSchema(stream);
                log.debug("Loaded rule JSON schema from classpath:{}", SCHEMA_RESOURCE);
            }
        }
        return schema;
    }

    /**
     * Validates the rule <em>document</em> — what the file actually says — against the schema.
     *
     * <p>{@link #validate(Rule)} cannot see a misspelled key, and for the same reason the workflow
     * validator could not: it serialises the parsed record back to JSON, and by then Jackson has
     * dropped every key it did not recognise, so {@code additionalProperties: false} is checking a
     * document that cannot contain an additional property. A rule file saying {@code "hitPolicy"}
     * as {@code "hitpolicy"} imported clean and silently took FIRST — the default — where its
     * author had asked for COLLECT.
     *
     * <p>Call it on the raw tree, before it is bound. It is the only check that can see a typo.
     */
    public void validateSource(JsonNode document, String source) {
        if (document == null) {
            return;
        }
        try {
            var violations = schema().validate(document.toString(), InputFormat.JSON);
            if (!violations.isEmpty()) {
                throw new RuleValidationException("Rule file '" + source + "' is invalid:\n"
                        + violations.stream()
                        .map(v -> v.getInstanceLocation() + ": " + v.getMessage())
                        .collect(Collectors.joining("\n")));
            }
        } catch (RuleValidationException e) {
            throw e;
        } catch (Exception e) {
            throw new RuleValidationException(
                    "Could not validate rule file '" + source + "': " + e.getMessage(), e);
        }
    }

    public void validate(Rule rule) {
        try {
            var violations = schema().validate(objectMapper.writeValueAsString(rule), InputFormat.JSON);
            var details = new ArrayList<>(violations.stream()
                    .map(v -> v.getInstanceLocation() + ": " + v.getMessage())
                    .collect(Collectors.toList()));
            details.addAll(semanticViolations(rule));
            if (!details.isEmpty()) {
                throw new RuleValidationException(
                        "Rule '" + rule.name() + "' is invalid:\n" + String.join("\n", details));
            }
        } catch (RuleValidationException e) {
            throw e;
        } catch (Exception e) {
            throw new RuleValidationException(
                    "Could not validate rule: " + e.getMessage(), e);
        }
    }

    /**
     * What is valid and probably not what its author meant: a cell that compares with a word outside quotes
     * ({@code != GOLD}), which is the name of a variable — here one that is not an input of the table — and a date
     * outside quotes, which is a subtraction. Nothing is refused for it: a cell may well compare with a process
     * variable the table does not declare ({@code <= creditLimit}), and only its author knows.
     */
    public List<String> warnings(Rule rule) {
        var warnings = new ArrayList<String>();
        if (!RuleType.DECISION_TABLE.equals(rule.type()) || rule.inputs() == null || rule.rows() == null) {
            return warnings;
        }
        var known = rule.inputs().stream().filter(java.util.Objects::nonNull).map(RuleValidator::root).collect(Collectors.toSet());
        for (int i = 0; i < rule.rows().size(); i++) {
            var cells = rule.rows().get(i).when();
            for (int c = 0; cells != null && c < cells.size(); c++) {
                var comparison = COMPARISON.matcher(cells.get(c) == null ? "" : cells.get(c).trim());
                if (!comparison.matches()) {
                    continue;
                }
                var operator = comparison.group(1);
                var operand = comparison.group(2);
                var where = "row " + i + " when[" + c + "]: '" + operator + " " + operand + "' ";
                if (UNQUOTED_DATE.matcher(operand).matches()) {
                    warnings.add(where + "is a subtraction, not a date: write " + operator + " '" + operand + "'");
                } else if (VARIABLE.matcher(operand).matches() && !WORDS_OF_THE_LANGUAGE.contains(operand)
                        && !known.contains(root(operand))) {
                    warnings.add(where + "compares with the variable " + operand + ", which is not an input of the table."
                            + " To compare with the text, write " + operator + " '" + operand + "'");
                }
            }
        }
        return warnings;
    }

    /** {@code order} of {@code order.total}: with one of its fields an input, another is a fact too. */
    private static String root(String variable) {
        return variable.trim().split("\\.")[0];
    }

    private List<String> semanticViolations(Rule rule) {
        var violations = new ArrayList<String>();
        if (RuleType.EXPRESSION.equals(rule.type())) {
            if (rule.when() != null && !rule.when().isBlank()) {
                checkExpression(rule.when(), "when", violations);
            }
            if (rule.then() != null) {
                rule.then().forEach(assignment ->
                        checkExpression(assignment.expression(), "then." + assignment.name(), violations));
            }
        }
        // A decision table missing inputs, outputs or rows is caught by the schema's own
        // conditional above — the arity loop below is guarded against it only so that it does not
        // run on half a table. What the catalogue cannot protect is a rule that never passed
        // through it (a REST or gRPC rule source): see DecisionTableEvaluator.requireTable.
        if (RuleType.DECISION_TABLE.equals(rule.type())
                && rule.inputs() != null && rule.outputs() != null && rule.rows() != null) {
            for (int i = 0; i < rule.rows().size(); i++) {
                var row = rule.rows().get(i);
                if (row.when() == null || row.when().size() != rule.inputs().size()) {
                    violations.add("row " + i + ": 'when' must have " + rule.inputs().size() + " cells (one per input)");
                } else {
                    for (int c = 0; c < row.when().size(); c++) {
                        var condition = cellConditionCompiler.compile(rule.inputs().get(c), row.when().get(c));
                        if (condition != null) {
                            checkExpression(condition, "row " + i + " when[" + c + "]", violations);
                        }
                    }
                }
                if (row.then() == null || row.then().size() != rule.outputs().size()) {
                    violations.add("row " + i + ": 'then' must have " + rule.outputs().size() + " cells (one per output)");
                } else {
                    for (int c = 0; c < row.then().size(); c++) {
                        checkExpression(row.then().get(c), "row " + i + " then[" + c + "]", violations);
                    }
                }
            }
        }
        return violations;
    }

    private void checkExpression(String expression, String where, List<String> violations) {
        try {
            expressionEvaluator.parse(expression);
        } catch (Exception e) {
            violations.add(where + ": invalid JEXL expression '" + expression + "' (" + e.getMessage() + ")");
        }
    }

    public static class RuleValidationException extends RuntimeException {
        public RuleValidationException(String message) {
            super(message);
        }

        public RuleValidationException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
