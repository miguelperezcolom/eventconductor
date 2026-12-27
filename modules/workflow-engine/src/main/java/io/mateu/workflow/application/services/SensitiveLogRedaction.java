package io.mateu.workflow.application.services;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.JsonStringEncoder;
import io.mateu.workflow.analysis.SensitiveVariableRules;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.crypto.VariableEnvelope;
import io.mateu.workflow.domain.aggregates.LogMessage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Keeps sensitive values out of a process's log — the lines its detail page, {@code GET .../logs} and the
 * MCP tools show, written by steps (an error that quotes a rendered request, a lock key computed from a
 * variable), workers ({@code TaskLogEmitted}) and the engine.
 *
 * <p>Applied where every line is stored ({@code LogMessageRepository.save}): when the process's definition
 * declares sensitive variables, every occurrence of one of their current values in the line is replaced
 * by {@value SensitiveVariableRules#MASK}, and so is any sealed value. A value that is a JSON object or list is
 * looked for whole and by its parts: an error names the item it failed on, not the list it came in. Values shorter than
 * {@value #MIN_REDACTED_LENGTH} characters are left alone — redacting "1" or "no" everywhere would make
 * the log unreadable and protect nothing. A process with nothing sensitive costs one map lookup.
 */
@Component
public class SensitiveLogRedaction {

    /** The shortest value redacted from a log line. */
    static final int MIN_REDACTED_LENGTH = 4;

    private static final JsonFactory JSON = new JsonFactory();

    /** What a JSON text says without saying anything of anybody, though long enough. */
    private static final Set<String> CONSTANTS = Set.of("true", "false", "null");

    private static final Pattern SEALED = Pattern.compile(Pattern.quote(VariableEnvelope.PREFIX) + "[A-Za-z0-9_.\\-]+:[A-Za-z0-9_\\-]+");

    private final SensitiveVariablePolicies policies;
    private final ObjectProvider<ProcessRepository> processes;

    public SensitiveLogRedaction(SensitiveVariablePolicies policies, ObjectProvider<ProcessRepository> processes) {
        this.policies = policies;
        this.processes = processes;
    }

    /** The line as it may be stored. */
    public LogMessage redact(LogMessage line) {
        if (line == null || line.getMessage() == null) {
            return line;
        }
        var redacted = redact(line.getProcessId(), line.getMessage());
        return redacted.equals(line.getMessage()) ? line : line.withMessage(redacted);
    }

    private static void addQuoted(String value, String text, Set<String> quoted) {
        if (value.length() >= MIN_REDACTED_LENGTH && value.length() <= text.length() && text.contains(value)) {
            quoted.add(value);
        }
    }

    /**
     * The texts and numbers inside a JSON value that {@code text} quotes; read as a stream, without building it.
     * {@code true}, {@code false} and {@code null} say nothing of anybody.
     */
    private static void addQuotedParts(String value, String text, Set<String> quoted) {
        var start = value.stripLeading();
        if (!start.startsWith("{") && !start.startsWith("[")) {
            return;
        }
        try (var parser = JSON.createParser(value)) {
            for (var token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token == JsonToken.VALUE_STRING) {
                    var part = parser.getText();
                    if (!CONSTANTS.contains(part)) {
                        addQuoted(part, text, quoted);
                        if (part.indexOf('"') >= 0 || part.indexOf('\\') >= 0 || part.indexOf('\n') >= 0) {
                            addQuoted(new String(JsonStringEncoder.getInstance().quoteAsString(part)), text, quoted); // as the JSON writes it
                        }
                    }
                } else if (token.isNumeric()) {
                    addQuoted(parser.getText(), text, quoted);
                    if (token == JsonToken.VALUE_NUMBER_FLOAT) {
                        addQuoted(parser.getDecimalValue().stripTrailingZeros().toPlainString(), text, quoted);
                    }
                }
            }
        } catch (java.io.IOException | ArithmeticException | NumberFormatException notJson) {
            // A text that only starts like JSON: looked for whole, and by what was read of it.
        }
    }

    /** {@code message} with the process's sensitive values (and any sealed value) masked. */
    public String redact(String processId, String message) {
        if (message == null) {
            return null;
        }
        var text = message.contains(VariableEnvelope.PREFIX)
                ? SEALED.matcher(message).replaceAll(SensitiveVariableRules.MASK) : message;
        var names = policies.ofProcessId(processId);
        if (names.isEmpty()) {
            return text;
        }
        var repository = processes.getIfAvailable();
        var process = repository == null ? null : repository.findById(processId).orElse(null);
        if (process == null || process.getVariables() == null) {
            return text;
        }
        // Only what the line quotes is kept, however large the values are.
        var quoted = new LinkedHashSet<String>();
        for (var variable : process.getVariables()) {
            if (variable != null && variable.value() != null && names.test(variable.name())) {
                addQuoted(variable.value(), text, quoted);
                addQuotedParts(variable.value(), text, quoted);
            }
        }
        // Longest first, so a value that contains another is masked whole.
        for (var value : quoted.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
            text = text.replace(value, SensitiveVariableRules.MASK);
        }
        return text;
    }
}
