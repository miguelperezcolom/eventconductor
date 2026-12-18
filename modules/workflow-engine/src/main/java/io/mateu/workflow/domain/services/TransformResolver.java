package io.mateu.workflow.domain.services;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.template.Templates;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Computes what a TRANSFORM step writes: each {@code set} entry rendered as a structured template against
 * the process ({@link TemplateContext}, the same context a REPLY or an HTTP body gets, with JSON-object and
 * array variables read as structure, as a step's {@code input} mapping reads them), and the {@code unset} names.
 *
 * <p>All or nothing: every value is rendered before anything is written, so a step that fails leaves the
 * process as it was. A value that renders to null fails the step too — in a TRANSFORM that is almost
 * always a misspelt variable, and a silent null would surface three steps later as something else; to
 * remove a variable, {@code unset} it.
 *
 * <p>Values are stored the way a worker's would be: text as is, numbers and booleans as their text, lists
 * and maps as JSON — so a later template reads {@code ${vipItems}} back as a list.
 */
public final class TransformResolver {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** What the step writes and removes, or why it could not be computed. */
    public record Result(List<Variable> written, List<String> removed, String error) {
        static Result failed(String error) {
            return new Result(List.of(), List.of(), error);
        }
    }

    public static Result resolve(Step step, Process process, String stepExecutionId) {
        var written = new ArrayList<Variable>();
        if (step.set() instanceof Map<?, ?> set && !set.isEmpty()) {
            // Read like an input mapping: a variable whose text is a JSON object or array is that structure,
            // so ${booking.guest} reads a field off a booking (see StepIoMapping#structured).
            var context = StepIoMapping.structured(TemplateContext.of(process, step, stepExecutionId), process, null);
            for (var entry : set.entrySet()) {
                var name = String.valueOf(entry.getKey());
                Object value;
                try {
                    value = Templates.render(entry.getValue(), context);
                } catch (Templates.TemplateException e) {
                    return Result.failed("set." + name + " could not be rendered: " + e.getMessage());
                }
                if (value == null) {
                    return Result.failed("set." + name + " rendered to null — is a variable it reads missing or"
                            + " misspelt? (to remove a variable, list it in unset)");
                }
                try {
                    written.add(new Variable(name, text(value)));
                } catch (JsonProcessingException e) {
                    return Result.failed("set." + name + " is not representable as JSON: " + e.getOriginalMessage());
                }
            }
        }
        var removed = step.unset() == null ? List.<String>of() : List.copyOf(step.unset());
        return new Result(written, removed, null);
    }

    private static String text(Object value) throws JsonProcessingException {
        if (value instanceof String text) {
            return text;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal.toPlainString();
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        if (value instanceof Map<?, ?> || value instanceof Collection<?> || value.getClass().isArray()) {
            return JSON.writeValueAsString(value);
        }
        return String.valueOf(value);
    }

    private TransformResolver() {
    }
}
