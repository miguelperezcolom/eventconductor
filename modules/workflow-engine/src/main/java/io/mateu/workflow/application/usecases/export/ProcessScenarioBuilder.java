package io.mateu.workflow.application.usecases.export;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.services.SensitiveVariableMasking;
import io.mateu.workflow.application.usecases.process.operate.OperatorAudit;
import io.mateu.workflow.crypto.SensitiveNames;
import io.mateu.workflow.crypto.VariableEnvelope;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.worker.FailureMarkers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Turns what the engine kept of a process — its step executions, its log and its variables — into a test-kit
 * scenario ({@link ScenarioDocument}): what started it, what each task, HTTP call, model call and agent answered in
 * order (failures and retries included), when a person completed a form or a message arrived, how far the clock
 * moved for its timers, backoffs and timeouts, and how it ended. A pure function, so every door (REST, MCP, console)
 * exports the same file.
 *
 * <h2>What is reconstructed, and from what</h2>
 * <ul>
 *   <li><b>Start variables</b>: the variables the START step saw.</li>
 *   <li><b>Answers</b>: a failure per {@code Error} line of the step's log (the worker's reason: {@code CODE: message},
 *       {@code [non-retryable]} when final); a completion with what the step wrote — its declared outputs
 *       ({@code outputVariables}, the keys of its {@code output} mapping, an HTTP_CALL's {@code http.output}, an
 *       LLM_CALL's or AGENT's {@code outputVariable}, a message's {@code messageVariables}), or else what changed in
 *       the process between the step and the next one to start after it. An HTTP_CALL's response is rebuilt from
 *       its {@code http.output} paths ({@code status}, {@code body.a.b}, {@code headers.x}); an {@code output} mapping
 *       of plain names is inverted.</li>
 *   <li><b>Time</b>: TIMERs, retry backoffs and timeouts become {@code advanceTime}, measured from what armed them.
 *       A backoff is given half as long again as it took (the test's backoff has its own jitter).</li>
 * </ul>
 * What it cannot replay faithfully goes into the header as a note.
 */
public final class ProcessScenarioBuilder {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The steps whose dispatches a scenario answers in {@code steps}, {@code http}, {@code llm} or {@code agents}. */
    private static final Set<StepType> ANSWERED = EnumSet.of(StepType.ACTION, StepType.HTTP_CALL, StepType.LLM_CALL,
            StepType.AGENT, StepType.RULE);
    /** Steps the orchestrator passes through: never asserted, never answered. */
    private static final Set<StepType> CONTROL = EnumSet.of(StepType.START, StepType.END, StepType.FORK,
            StepType.JOIN, StepType.CHOICE);

    private static final Pattern RETRY_SCHEDULED = Pattern.compile("^Auto-retry attempt \\d+ for step .* scheduled in (\\d+) ms.*");
    private static final Pattern BACKOFF_ELAPSED = Pattern.compile("^Backoff elapsed; re-dispatching step .*");
    private static final Pattern TIMED_OUT = Pattern.compile("^Step timed out.*");
    private static final Pattern CORRELATED = Pattern.compile("^Message '(.*)' correlated with key '(.*)'$");
    private static final Pattern CODE = Pattern.compile("^([A-Za-z][A-Za-z0-9_.\\-]*)(?::\\s*(.*))?$", Pattern.DOTALL);
    private static final Pattern IDENTIFIER = Pattern.compile("^(?:result\\.)?([A-Za-z_$][A-Za-z0-9_$]*)$");
    private static final Pattern BODY_PATH = Pattern.compile("^body(?:\\.[A-Za-z_$][A-Za-z0-9_$]*)*$");
    private static final Pattern HEADER_PATH = Pattern.compile("^headers\\.([A-Za-z0-9_\\-]+)$");
    private static final Pattern HTTP_STATUS_CODE = Pattern.compile("^HTTP_(\\d{3})$");

    private final Process process;
    private final List<StepExecution> executions;
    private final Map<String, List<LogMessage>> logsByExecution = new HashMap<>();
    private final List<LogMessage> logs;
    private final ProcessScenarioOptions options;
    private final LocalDateTime exportedAt;
    private final Map<String, Step> definitionSteps = new LinkedHashMap<>();
    private final SensitiveNames sensitive;
    private final SensitiveNames masked;
    private final Set<String> maskedNames = new TreeSet<>();
    private final Set<String> notes = new LinkedHashSet<>();
    private final LocalDateTime origin;

    private ProcessScenarioBuilder(Process process, List<StepExecution> executions, List<LogMessage> logs,
                                   ProcessScenarioOptions options, LocalDateTime exportedAt) {
        this.process = process;
        this.executions = executions.stream()
                .sorted(Comparator.comparing(StepExecution::getStartedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparingLong(StepExecution::getOrder))
                .toList();
        this.logs = logs.stream()
                .sorted(Comparator.comparing(LogMessage::getTimestamp, Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
        this.logs.forEach(line -> {
            if (line.getStepExecutionId() != null) {
                logsByExecution.computeIfAbsent(line.getStepExecutionId(), id -> new ArrayList<>()).add(line);
            }
        });
        this.options = options == null ? ProcessScenarioOptions.defaults() : options;
        this.exportedAt = exportedAt;
        this.sensitive = SensitiveVariableMasking.namesOf(process);
        this.masked = SensitiveNames.of(this.options.mask());
        var start = process.getStarted() != null ? process.getStarted() : process.getCreated();
        this.origin = start != null ? start : this.executions.stream().map(StepExecution::getStartedAt)
                .filter(Objects::nonNull).findFirst().orElse(exportedAt);
        readDefinition();
    }

    /**
     * The scenario of {@code process}.
     *
     * @param executions its step executions (any order)
     * @param logs       its log (any order)
     * @param exportedAt the moment of the export, for the header
     */
    public static ProcessScenario build(Process process, List<StepExecution> executions, List<LogMessage> logs,
                                        ProcessScenarioOptions options, LocalDateTime exportedAt) {
        return new ProcessScenarioBuilder(process, executions == null ? List.of() : executions,
                logs == null ? List.of() : logs, options, exportedAt).build();
    }

    // ---------------------------------------------------------------- the scenario

    private ProcessScenario build() {
        var body = new LinkedHashMap<String, Object>();
        var key = process.getBusinessKey();
        body.put("name", process.getWorkflowDefinitionId() + " — process " + (key != null ? key : process.getId())
                + " (" + process.getStatus() + ")");
        body.put("description", "Exported from process " + process.getId() + " of " + process.getWorkflowDefinitionId()
                + " v" + process.getWorkflowDefinitionVersion() + (exportedAt == null ? "" : " on " + exportedAt.withNano(0)));
        body.put("workflow", process.getWorkflowDefinitionId());
        if (key != null && !key.isBlank()) {
            body.put("businessKey", key);
        }
        var startVariables = startVariables();
        if (!startVariables.isEmpty()) {
            body.put("variables", shown(startVariables));
        }

        var outputs = new Outputs(startVariables);
        var answers = new Answers();
        var timeline = new ArrayList<Event>();
        for (var execution : executions) {
            var step = stepOf(execution);
            if (step == null || step.type() == null || execution.getStartedAt() == null && execution.getDispatchCount() == 0) {
                continue;
            }
            if (execution.isContainer()) {
                // A forEach runs no task of its own: its iterations are answered, in the order they ran.
                notes.add("step '" + step.id() + "' runs for each item: its iterations are answered in the order they"
                        + " were dispatched, which a parallel forEach may not repeat");
                continue;
            }
            exportExecution(execution, step, outputs, answers, timeline);
        }
        answers.writeInto(body);
        var then = then(timeline);
        if (!then.isEmpty()) {
            body.put("then", then);
        }
        body.put("expect", expect(startVariables, answers));

        var document = new ScenarioDocument(body);
        document.comment("Exported by EventConductor from process " + process.getId() + " (" + process.getStatus() + ")"
                + " of " + process.getWorkflowDefinitionId() + " v" + process.getWorkflowDefinitionVersion()
                + (key != null ? ", business key " + key : "") + ".");
        document.comment("Run it with @ScenarioSource (workflow-test) against the project's definitions: it replays the"
                + " answers and waits of that run.");
        if (!maskedNames.isEmpty()) {
            document.comment("Masked — placeholders of the same type, not the real values (not asserted in expect): "
                    + String.join(", ", maskedNames));
        }
        if (options.includeSensitive() && !sensitive.isEmpty()) {
            document.comment("Sensitive values are included in clear (includeSensitive): keep this file out of"
                    + " version control and shared places, or mask them before you commit it.");
        }
        if (!notes.isEmpty()) {
            document.comment("Not replayed as it happened:");
            notes.forEach(note -> document.comment("  - " + note));
        }
        return new ProcessScenario(document, fileName(), List.copyOf(maskedNames), List.copyOf(notes),
                options.includeSensitive() && !sensitive.isEmpty());
    }

    private void exportExecution(StepExecution execution, Step step, Outputs outputs, Answers answers, List<Event> timeline) {
        var type = step.type();
        var lines = logsByExecution.getOrDefault(execution.getId(), List.of());
        lines.stream().filter(OperatorAudit::isOperatorLine).forEach(line -> notes.add("an operator acted on step '"
                + execution.getStepId() + "' (" + abbreviate(line.getMessage()) + "): not part of the scenario"));
        // Every retry backoff and timeout of the step, measured from what armed it.
        var attemptStart = firstMoment(execution, lines);
        LocalDateTime retryArmed = null;
        long retryMillis = 0;
        for (var line : lines) {
            var message = line.getMessage() == null ? "" : line.getMessage();
            var scheduled = RETRY_SCHEDULED.matcher(message);
            if (scheduled.matches()) {
                retryArmed = line.getTimestamp();
                retryMillis = Long.parseLong(scheduled.group(1));
            } else if (BACKOFF_ELAPSED.matcher(message).matches() && retryArmed != null) {
                var took = Math.max(millis(retryArmed, line.getTimestamp()), retryMillis);
                timeline.add(Event.timed(line.getTimestamp(), retryArmed, Duration.ofMillis(took + took / 2)));
                attemptStart = line.getTimestamp();
                retryArmed = null;
            } else if (TIMED_OUT.matcher(message).matches() && attemptStart != null) {
                timeline.add(Event.timed(line.getTimestamp(), attemptStart, Duration.ofMillis(millis(attemptStart, line.getTimestamp()))));
            }
        }
        if (execution.getStatus() == StepExecutionStatus.TIMEOUT && lines.stream().noneMatch(l -> l.getMessage() != null
                && TIMED_OUT.matcher(l.getMessage()).matches()) && execution.getFinishedAt() != null && attemptStart != null) {
            timeline.add(Event.timed(execution.getFinishedAt(), attemptStart,
                    Duration.ofMillis(millis(attemptStart, execution.getFinishedAt()))));
        }

        if (safely(step::awaitsReply)) {
            notes.add("step '" + step.id() + "' waits for a reply message after its request: add the sendMessage that"
                    + " answered it to 'then'");
        }
        switch (type) {
            case ACTION, HTTP_CALL, LLM_CALL, AGENT, RULE -> {
                if (type == StepType.RULE && !options.stubRules()) {
                    if (execution.getStatus() == StepExecutionStatus.COMPLETED) {
                        outputs.completed(execution, step);
                    }
                    notes.add("RULE step '" + step.id() + "' runs for real in the test (stubRules=true answers it"
                            + " with what it returned)");
                    return;
                }
                for (var attempt : attempts(execution, lines)) {
                    answers.add(step, attempt.complete() ? answerOf(step, outputs.completed(execution, step)) : attempt.answer());
                }
            }
            case USER_TASK -> {
                if (execution.getStatus() == StepExecutionStatus.COMPLETED) {
                    var values = outputs.completed(execution, step);
                    var arguments = new LinkedHashMap<String, Object>();
                    arguments.put("step", step.id());
                    arguments.put("values", shown(values));
                    timeline.add(Event.action(execution.getFinishedAt(), Map.of("completeUserTask", arguments)));
                }
            }
            case WAIT_FOR_MESSAGE -> {
                if (execution.getStatus() == StepExecutionStatus.COMPLETED) {
                    var values = outputs.completed(execution, step);
                    if (step.onEvent() != null) {
                        notes.add("step '" + step.id() + "' was woken by an event (onEvent): add a publishEvent to 'then'");
                        return;
                    }
                    var message = new LinkedHashMap<String, Object>();
                    String correlationKey = null;
                    String name = step.messageWait() != null ? step.messageWait().messageName() : step.messageName();
                    for (var line : lines) {
                        var correlated = CORRELATED.matcher(line.getMessage() == null ? "" : line.getMessage());
                        if (correlated.matches()) {
                            name = correlated.group(1);
                            correlationKey = correlated.group(2);
                        }
                    }
                    message.put("name", name);
                    if (correlationKey != null && !correlationKey.equals(process.getBusinessKey())) {
                        message.put("correlationKey", correlationKey);
                    }
                    if (!values.isEmpty()) {
                        message.put("variables", shown(values));
                    }
                    timeline.add(Event.action(execution.getFinishedAt(), Map.of("sendMessage", message)));
                }
            }
            case TIMER -> {
                if (execution.getStatus() == StepExecutionStatus.COMPLETED && execution.getStartedAt() != null
                        && execution.getFinishedAt() != null) {
                    if (step.untilVariable() != null || step.until() != null) {
                        notes.add("TIMER '" + step.id() + "' waits until a date: the test clock moves by the time it"
                                + " waited, which reaches that date only if the test starts at the same moment");
                    }
                    timeline.add(Event.timed(execution.getFinishedAt(), execution.getStartedAt(),
                            Duration.ofMillis(millis(execution.getStartedAt(), execution.getFinishedAt()))));
                    outputs.completed(execution, step);
                }
            }
            case PROCESS -> {
                if (execution.getStatus() == StepExecutionStatus.COMPLETED) {
                    outputs.completed(execution, step);
                }
                notes.add("PROCESS step '" + step.id() + "' starts its child in the test: the child's own tasks are not"
                        + " in this file (export the child process too, or stub them)");
            }
            default -> {
                if (execution.getStatus() == StepExecutionStatus.COMPLETED) {
                    outputs.completed(execution, step);
                }
            }
        }
    }

    // ---------------------------------------------------------------- answers

    /** One dispatch of a step and how it ended: a failure or a timeout, a completion (filled in later), or no reply yet. */
    private record Attempt(Map<String, Object> answer, boolean complete) {
        static Attempt completion() {
            return new Attempt(null, true);
        }

        static Attempt of(Map<String, Object> answer) {
            return new Attempt(answer, false);
        }
    }

    private List<Attempt> attempts(StepExecution execution, List<LogMessage> lines) {
        var type = stepOf(execution).type();
        var attempts = new ArrayList<Attempt>();
        for (var line : lines) {
            if (!"Error".equalsIgnoreCase(line.getMessageType()) || OperatorAudit.isOperatorLine(line)) {
                continue;
            }
            var message = line.getMessage() == null ? "" : line.getMessage().strip();
            if (TIMED_OUT.matcher(message).matches()) {
                attempts.add(Attempt.of(type == StepType.ACTION || type == StepType.RULE
                        ? map("timeout", true) : failure(type, "TIMEOUT", null, true)));
                if (type != StepType.ACTION && type != StepType.RULE) {
                    notes.add("step '" + execution.getStepId() + "' timed out: a " + type + " answer cannot say so, so"
                            + " it is answered with a failure");
                }
                continue;
            }
            if (message.contains("could not be rendered") || message.contains("could not be mapped")) {
                notes.add("step '" + execution.getStepId() + "': " + abbreviate(message) + " — the engine's own error,"
                        + " which the test reproduces only if the definition is the same");
                continue;
            }
            var nonRetryable = FailureMarkers.isNonRetryable(message);
            var reason = nonRetryable ? message.substring(FailureMarkers.NON_RETRYABLE.length()).strip() : message;
            if (reason.startsWith("Task status changed to")) {
                reason = "FAILED";
            }
            var parsed = CODE.matcher(reason);
            String code;
            String detail = null;
            if (parsed.matches() && parsed.group(1).length() <= 64) {
                code = parsed.group(1);
                detail = parsed.group(2);
            } else {
                code = "FAILED";
                detail = reason;
            }
            attempts.add(Attempt.of(failure(type, code, detail, !nonRetryable)));
        }
        var status = execution.getStatus();
        if (status == StepExecutionStatus.COMPLETED) {
            attempts.add(Attempt.completion());
        } else if (status != null && status.keepsTheProcessInFlight() && status != StepExecutionStatus.AWAITING_RETRY) {
            // Dispatched and not answered yet: the test's dispatch waits too.
            if (type == StepType.ACTION || type == StepType.RULE) {
                attempts.add(Attempt.of(map("timeout", true)));
            } else {
                notes.add(type + " '" + execution.getStepId() + "' was still waiting for its answer, which a " + type
                        + " stub cannot leave unanswered: the test goes on past it");
            }
        } else if (status == StepExecutionStatus.ERROR && attempts.isEmpty()) {
            attempts.add(Attempt.of(failure(type, "FAILED", null, !execution.isFailureNonRetryable())));
        }
        return attempts;
    }

    /** A failed dispatch, as the section of its step type writes it. */
    private Map<String, Object> failure(StepType type, String code, String detail, boolean retryable) {
        var answer = new LinkedHashMap<String, Object>();
        if (type == StepType.HTTP_CALL) {
            var status = HTTP_STATUS_CODE.matcher(code);
            if (status.matches()) {
                answer.put("status", Integer.parseInt(status.group(1)));
                if (detail != null && !detail.isBlank()) {
                    answer.put("body", detail);
                }
                return answer;
            }
            if ("HTTP_IO".equals(code)) {
                answer.put("ioError", true);
                return answer;
            }
            notes.add("an HTTP_CALL failed with " + code + ", which an http answer cannot express: answered as an I/O error");
            answer.put("ioError", true);
            return answer;
        }
        answer.put("fail", code);
        if (type == StepType.AGENT) {
            if (detail != null && !detail.isBlank()) {
                answer.put("message", detail);
            }
            return answer;
        }
        if (!retryable) {
            answer.put("retryable", false);
        }
        if (type != StepType.LLM_CALL && detail != null && !detail.isBlank()) {
            answer.put("message", detail);
        }
        return answer;
    }

    /** A completed dispatch, as the section of its step type writes it. */
    private Map<String, Object> answerOf(Step step, Map<String, Object> written) {
        return switch (step.type()) {
            case HTTP_CALL -> httpResponse(step, written);
            case LLM_CALL -> map("answer", llmAnswer(step, written));
            case AGENT -> map("output", shownValue(step.agent() == null ? null : step.agent().outputVariable(),
                    step.agent() == null || step.agent().outputVariable() == null ? "" : written.getOrDefault(step.agent().outputVariable(), "")));
            default -> map("complete", raw(step, shown(written)));
        };
    }

    /**
     * What the model answered: the text its {@code outputVariable} holds, or else a JSON object rebuilt from its
     * {@code output} paths ({@code json.a.b}).
     */
    @SuppressWarnings("unchecked")
    private Object llmAnswer(Step step, Map<String, Object> written) {
        var llm = step.llm();
        if (llm == null) {
            return "";
        }
        if (llm.outputVariable() != null && written.containsKey(llm.outputVariable())) {
            return shownValue(llm.outputVariable(), written.get(llm.outputVariable()));
        }
        var answer = new LinkedHashMap<String, Object>();
        if (llm.output() != null) {
            llm.output().forEach((name, path) -> {
                var trimmed = path == null ? "" : path.strip();
                if (!written.containsKey(name)) {
                    return;
                }
                if (!trimmed.matches("^json(\\.[A-Za-z_$][A-Za-z0-9_$]*)+$")) {
                    notes.add("LLM_CALL '" + step.id() + "' reads '" + trimmed + "' from its answer, which cannot be"
                            + " rebuilt: complete its answer by hand");
                    return;
                }
                var node = answer;
                var parts = trimmed.substring("json.".length()).split("\\.");
                for (int i = 0; i < parts.length - 1; i++) {
                    var next = node.get(parts[i]);
                    if (!(next instanceof Map)) {
                        next = new LinkedHashMap<String, Object>();
                        node.put(parts[i], next);
                    }
                    node = (LinkedHashMap<String, Object>) next;
                }
                node.put(parts[parts.length - 1], shownValue(name, written.get(name)));
            });
        }
        return answer.isEmpty() ? "" : answer;
    }

    /** What the worker returned, given what reached the process: an {@code output} mapping of plain names, inverted. */
    private Map<String, Object> raw(Step step, Map<String, Object> written) {
        if (step.output() == null || step.output().isEmpty()) {
            return written;
        }
        var returned = new LinkedHashMap<String, Object>();
        step.output().forEach((target, expression) -> {
            var plain = expression == null ? null : IDENTIFIER.matcher(expression.strip());
            if (plain != null && plain.matches()) {
                if (written.containsKey(target)) {
                    returned.put(plain.group(1), written.get(target));
                }
            } else {
                notes.add("step '" + step.id() + "' maps its output with '" + target + ": " + expression + "', which"
                        + " cannot be inverted: its answer returns '" + target + "' as written to the process — adjust it");
                if (written.containsKey(target)) {
                    returned.put(target, written.get(target));
                }
            }
        });
        return returned;
    }

    /** The response an HTTP_CALL got, rebuilt from its {@code http.output} paths and what they wrote. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> httpResponse(Step step, Map<String, Object> written) {
        var response = new LinkedHashMap<String, Object>();
        var http = step.http();
        var status = http != null && http.successStatus() != null && !http.successStatus().isEmpty()
                ? http.successStatus().getFirst() : 200;
        Object body = null;
        var headers = new LinkedHashMap<String, Object>();
        if (http != null && http.output() != null) {
            for (var entry : http.output().entrySet()) {
                var path = entry.getValue() == null ? "" : entry.getValue().strip();
                if (!written.containsKey(entry.getKey())) {
                    continue;
                }
                var value = shownValue(entry.getKey(), written.get(entry.getKey()));
                var header = HEADER_PATH.matcher(path);
                if ("status".equals(path) && value != null) {
                    try {
                        status = Integer.parseInt(String.valueOf(value));
                    } catch (NumberFormatException notANumber) {
                        notes.add("HTTP_CALL '" + step.id() + "' wrote a status that is not a number");
                    }
                } else if ("body".equals(path)) {
                    body = value;
                } else if (BODY_PATH.matcher(path).matches()) {
                    if (!(body instanceof Map)) {
                        body = new LinkedHashMap<String, Object>();
                    }
                    var node = (Map<String, Object>) body;
                    var parts = path.substring("body.".length()).split("\\.");
                    for (int i = 0; i < parts.length - 1; i++) {
                        var next = node.get(parts[i]);
                        if (!(next instanceof Map)) {
                            next = new LinkedHashMap<String, Object>();
                            node.put(parts[i], next);
                        }
                        node = (Map<String, Object>) next;
                    }
                    node.put(parts[parts.length - 1], value);
                } else if (header.matches()) {
                    headers.put(header.group(1), String.valueOf(value));
                } else {
                    notes.add("HTTP_CALL '" + step.id() + "' reads '" + path + "' from its response, which cannot be"
                            + " rebuilt: complete its body by hand");
                }
            }
        }
        if (status != 200) {
            response.put("status", status);
        }
        if (body != null) {
            response.put("body", body);
        }
        if (!headers.isEmpty()) {
            response.put("headers", headers);
        }
        return response;
    }

    /** The answers of each section, by step id, in dispatch order. */
    private final class Answers {
        private final Map<String, Map<String, List<Map<String, Object>>>> sections = new LinkedHashMap<>();
        private final Map<String, Integer> dispatches = new LinkedHashMap<>();

        void add(Step step, Map<String, Object> answer) {
            if (answer == null) {
                return;
            }
            var section = switch (step.type()) {
                case HTTP_CALL -> "http";
                case LLM_CALL -> "llm";
                case AGENT -> "agents";
                default -> "steps";
            };
            sections.computeIfAbsent(section, s -> new LinkedHashMap<>())
                    .computeIfAbsent(step.id(), id -> new ArrayList<>()).add(answer);
            dispatches.merge(step.id(), 1, Integer::sum);
        }

        void writeInto(Map<String, Object> body) {
            for (var section : List.of("steps", "http", "llm", "agents")) {
                var answers = sections.get(section);
                if (answers == null) {
                    continue;
                }
                var written = new LinkedHashMap<String, Object>();
                answers.forEach((stepId, list) -> written.put(stepId, list.size() == 1 ? list.getFirst() : list));
                body.put(section, written);
            }
        }

        /** Steps dispatched more than once (retries, loops), and how often. */
        Map<String, Integer> repeated() {
            var repeated = new LinkedHashMap<String, Integer>();
            dispatches.forEach((stepId, count) -> {
                if (count > 1) {
                    repeated.put(stepId, count);
                }
            });
            return repeated;
        }
    }

    // ---------------------------------------------------------------- what each step wrote

    /**
     * What each completed step wrote to the process. Its declared outputs when it declares them; otherwise what
     * changed between the variables it started with and those the next step to start after it saw — a step that
     * follows it in the graph, or the process as it is now when none has started.
     */
    private final class Outputs {
        private final Map<String, String> known;

        Outputs(Map<String, String> startVariables) {
            this.known = new LinkedHashMap<>(startVariables);
        }

        Map<String, Object> completed(StepExecution execution, Step step) {
            if (execution.isIteration()) {
                return asObjects(execution.output());
            }
            var after = after(execution);
            var declared = declaredOutputs(step);
            var written = new LinkedHashMap<String, String>();
            if (!declared.isEmpty()) {
                var current = variables(process.getVariables());
                for (var name : declared) {
                    if (after.containsKey(name)) {
                        written.put(name, after.get(name));
                    } else if (current.containsKey(name)) {
                        written.put(name, current.get(name));
                    }
                }
            } else {
                var before = step.input() == null || step.input().isEmpty()
                        ? withoutInternals(variables(execution.getVariables())) : known;
                after.forEach((name, value) -> {
                    if (!Objects.equals(before.get(name), value) && !Objects.equals(known.get(name), value)
                            && !writtenByAnotherStep(name, execution)) {
                        written.put(name, value);
                    }
                });
            }
            known.putAll(written);
            return asObjects(written);
        }

        /** The process variables as they stood once {@code execution} completed. */
        private Map<String, String> after(StepExecution execution) {
            var finished = execution.getFinishedAt();
            StepExecution next = null;
            if (finished != null) {
                for (var candidate : executions) {
                    if (candidate == execution || candidate.isIteration() || candidate.getStartedAt() == null
                            || candidate.getStartedAt().isBefore(finished) || !follows(candidate, execution.getStepId())) {
                        continue;
                    }
                    var step = stepOf(candidate);
                    if (step == null || step.input() != null && !step.input().isEmpty() || step.forEach() != null) {
                        continue;
                    }
                    if (next == null || candidate.getStartedAt().isBefore(next.getStartedAt())) {
                        next = candidate;
                    }
                }
            }
            return withoutInternals(variables(next != null ? next.getVariables() : process.getVariables()));
        }

        /** Whether another step declares {@code name} as an output — so a change of it is not this one's. */
        private boolean writtenByAnotherStep(String name, StepExecution execution) {
            for (var step : definitionSteps.values()) {
                if (!step.id().equals(execution.getStepId()) && declaredOutputs(step).contains(name)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** The names a step writes under, as its definition declares them; empty when it does not say. */
    static List<String> declaredOutputs(Step step) {
        var names = new LinkedHashSet<String>();
        if (step.outputVariables() != null) {
            names.addAll(step.outputVariables());
        }
        if (step.output() != null) {
            names.addAll(step.output().keySet());
        }
        if (step.http() != null && step.http().output() != null) {
            names.addAll(step.http().output().keySet());
        }
        if (step.llm() != null && step.llm().outputVariable() != null) {
            names.add(step.llm().outputVariable());
        }
        if (step.llm() != null && step.llm().output() != null) {
            names.addAll(step.llm().output().keySet());
        }
        if (step.agent() != null && step.agent().outputVariable() != null) {
            names.add(step.agent().outputVariable());
        }
        if (step.type() == StepType.WAIT_FOR_MESSAGE && step.messageVariables() != null) {
            names.addAll(step.messageVariables());
        }
        names.remove(null);
        return List.copyOf(names);
    }

    /** Whether {@code candidate}'s step comes after {@code stepId} in the graph. */
    private boolean follows(StepExecution candidate, String stepId) {
        var seen = new java.util.HashSet<String>();
        var pending = new java.util.ArrayDeque<String>();
        pending.add(candidate.getStepId());
        while (!pending.isEmpty()) {
            var current = definitionSteps.get(pending.poll());
            if (current == null) {
                continue;
            }
            for (var predecessor : predecessors(current)) {
                if (predecessor.equals(stepId)) {
                    return true;
                }
                if (seen.add(predecessor)) {
                    pending.add(predecessor);
                }
            }
        }
        return false;
    }

    private static boolean safely(java.util.function.BooleanSupplier test) {
        try {
            return test.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static List<String> predecessors(Step step) {
        try {
            return step.preconditionIds();
        } catch (RuntimeException e) {
            return step.preconditionStepId() == null ? List.of() : List.of(step.preconditionStepId());
        }
    }

    // ---------------------------------------------------------------- time

    /** Something that moved the process on: a timed wake-up (timer, backoff, timeout) or an outside action. */
    private record Event(LocalDateTime at, LocalDateTime armed, Duration waited, Map<String, Object> action) {
        static Event timed(LocalDateTime at, LocalDateTime armed, Duration waited) {
            return new Event(at, armed, waited, null);
        }

        static Event action(LocalDateTime at, Map<String, Object> action) {
            return new Event(at, null, null, action);
        }
    }

    /**
     * The scenario's {@code then}: the actions in the order they happened, with the clock moved for every timed
     * wake-up. A wake-up happens in the test as long after what armed it as it did in the run; what armed it
     * happened in the test when the last thing before it did (the stubs answer at once, so the test's clock runs
     * ahead of nothing). Moves are rounded up to whole seconds.
     */
    private List<Object> then(List<Event> timeline) {
        var ordered = timeline.stream().filter(e -> e.at() != null)
                .sorted(Comparator.comparing(Event::at).thenComparing(e -> e.action() != null)).toList();
        var then = new ArrayList<Object>();
        var happened = new ArrayList<long[]>();   // {real ms since the start, test ms since the start}
        long position = 0;
        for (var event : ordered) {
            var at = millis(origin, event.at());
            if (event.action() == null) {
                var armed = event.armed() == null ? 0 : millis(origin, event.armed());
                long base = 0;
                for (var earlier : happened) {
                    if (earlier[0] <= armed) {
                        base = Math.max(base, earlier[1]);
                    }
                }
                var due = base + roundUp(event.waited().toMillis());
                if (due > position) {
                    advance(then, due - position);
                    position = due;
                }
                happened.add(new long[]{at, due});
            } else {
                then.add(event.action());
                happened.add(new long[]{at, position});
            }
        }
        return then;
    }

    private static void advance(List<Object> then, long millis) {
        var by = Duration.ofMillis(millis);
        if (!then.isEmpty() && then.getLast() instanceof Map<?, ?> last && last.containsKey("advanceTime")) {
            by = by.plus(Duration.parse(String.valueOf(last.get("advanceTime"))));
            then.removeLast();
        }
        then.add(Map.of("advanceTime", by.toString()));
    }

    private static long roundUp(long millis) {
        return Math.max(1, (millis + 999) / 1000) * 1000;
    }

    private static long millis(LocalDateTime from, LocalDateTime to) {
        return from == null || to == null ? 0 : Math.max(0, Duration.between(from, to).toMillis());
    }

    private static LocalDateTime firstMoment(StepExecution execution, List<LogMessage> lines) {
        var first = execution.getStartedAt();
        for (var line : lines) {
            if (line.getTimestamp() != null && (first == null || line.getTimestamp().isBefore(first))) {
                first = line.getTimestamp();
            }
        }
        return first;
    }

    // ---------------------------------------------------------------- the end

    private Map<String, Object> expect(Map<String, String> startVariables, Answers answers) {
        var expect = new LinkedHashMap<String, Object>();
        var status = process.getStatus();
        if (status == ProcessStatus.PAUSED) {
            notes.add("the process was PAUSED by an operator: the test expects it RUNNING");
            status = ProcessStatus.RUNNING;
        }
        if (status != null) {
            expect.put("status", status.name());
        }
        var latest = new LinkedHashMap<String, StepExecution>();
        var passed = new LinkedHashSet<String>();
        executions.stream()
                .filter(e -> !e.isIteration())
                .sorted(Comparator.comparing(StepExecution::getFinishedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparingLong(StepExecution::getOrder))
                .forEach(e -> {
                    latest.merge(e.getStepId(), e, (a, b) -> !b.isSuperseded() && (a.isSuperseded() || b.getOrder() >= a.getOrder()) ? b : a);
                    var step = stepOf(e);
                    if (e.getStatus() == StepExecutionStatus.COMPLETED && step != null && !CONTROL.contains(step.type())) {
                        passed.add(e.getStepId());
                    }
                });
        if (!passed.isEmpty()) {
            expect.put("passedSteps", List.copyOf(passed));
        }
        var notPassed = new ArrayList<String>();
        var waiting = new ArrayList<String>();
        var failed = new LinkedHashMap<String, Object>();
        latest.forEach((stepId, execution) -> {
            var step = stepOf(execution);
            if (step == null || CONTROL.contains(step.type()) || passed.contains(stepId)) {
                return;
            }
            var stepStatus = execution.getStatus();
            if (stepStatus == StepExecutionStatus.CREATED || stepStatus == StepExecutionStatus.CANCELLED) {
                notPassed.add(stepId);
            } else if (stepStatus != null && stepStatus.keepsTheProcessInFlight()) {
                waiting.add(stepId);
            } else if (stepStatus == StepExecutionStatus.ERROR || stepStatus == StepExecutionStatus.TIMEOUT) {
                failed.put(stepId, stepStatus.name());
            }
        });
        if (!notPassed.isEmpty()) {
            expect.put("notPassedSteps", notPassed);
        }
        if (!waiting.isEmpty() && (status == ProcessStatus.RUNNING)) {
            expect.put("waitingAt", waiting.size() == 1 ? waiting.getFirst() : waiting);
        }
        if (!failed.isEmpty()) {
            expect.put("stepStatuses", failed);
        }
        var variables = expectedVariables(startVariables);
        if (!variables.isEmpty()) {
            expect.put("variables", variables);
        }
        var repeated = answers.repeated();
        if (!repeated.isEmpty()) {
            expect.put("invocations", repeated);
        }
        return expect;
    }

    private Map<String, Object> expectedVariables(Map<String, String> startVariables) {
        var current = withoutInternals(variables(process.getVariables()));
        var chosen = new LinkedHashMap<String, String>();
        if (!options.variables().isEmpty()) {
            for (var name : options.variables()) {
                if (current.containsKey(name)) {
                    chosen.put(name, current.get(name));
                } else {
                    notes.add("the variable '" + name + "' asked for in expect is not in the process");
                }
            }
        } else {
            switch (options.expectVariables()) {
                case NONE -> {
                }
                case ALL -> chosen.putAll(current);
                case CHANGED -> current.forEach((name, value) -> {
                    if (!Objects.equals(startVariables.get(name), value)) {
                        chosen.put(name, value);
                    }
                });
            }
        }
        var expected = new LinkedHashMap<String, Object>();
        chosen.forEach((name, value) -> {
            if (isMasked(name, value)) {
                maskedNames.add(name);
                return;
            }
            if (options.expectVariables() == ProcessScenarioOptions.ExpectVariables.CHANGED && options.variables().isEmpty()
                    && expected.size() >= ProcessScenarioOptions.MAX_CHANGED_VARIABLES) {
                notes.add("expect asserts the first " + ProcessScenarioOptions.MAX_CHANGED_VARIABLES + " variables the"
                        + " process wrote (expectVariables=all, or variables=a,b, for others)");
                return;
            }
            expected.put(name, typed(value));
        });
        return expected;
    }

    // ---------------------------------------------------------------- variables and masking

    private Map<String, String> startVariables() {
        var start = executions.stream()
                .filter(e -> !e.isIteration() && e.getStartedAt() != null)
                .filter(e -> {
                    var step = stepOf(e);
                    return step != null && step.type() == StepType.START;
                })
                .findFirst()
                .or(() -> executions.stream().filter(e -> !e.isIteration() && e.getStartedAt() != null
                        && (stepOf(e) == null || stepOf(e).input() == null || stepOf(e).input().isEmpty())).findFirst());
        if (start.isEmpty()) {
            notes.add("no step of the process has started: the start variables are the process's current ones");
            return withoutInternals(variables(process.getVariables()));
        }
        return withoutInternals(variables(start.get().getVariables()));
    }

    private Map<String, Object> shown(Map<String, ?> values) {
        var shown = new LinkedHashMap<String, Object>();
        values.forEach((name, value) -> shown.put(name, shownValue(name, value)));
        return shown;
    }

    /** {@code value} as exported: itself, or a placeholder of its shape when {@code name} is masked. */
    private Object shownValue(String name, Object value) {
        var text = value instanceof String string ? string : null;
        if (name != null && isMasked(name, text) || text != null && VariableEnvelope.isSealed(text)) {
            if (name != null) {
                maskedNames.add(name);
            }
            return placeholder(value instanceof String string ? typed(string) : value);
        }
        return value instanceof String string ? typed(string) : value;
    }

    private boolean isMasked(String name, String value) {
        return (!options.includeSensitive() && sensitive.test(name)) || masked.test(name)
                || value != null && VariableEnvelope.isSealed(value);
    }

    /** A value of the same JSON shape that tells nothing: text {@value SensitiveVariableMasking#MASK}, 0, false, the same keys. */
    static Object placeholder(Object value) {
        if (value instanceof Map<?, ?> object) {
            var masked = new LinkedHashMap<String, Object>();
            object.forEach((key, member) -> masked.put(String.valueOf(key), placeholder(member)));
            return masked;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(ProcessScenarioBuilder::placeholder).toList();
        }
        if (value instanceof Number) {
            return 0;
        }
        if (value instanceof Boolean) {
            return false;
        }
        if (value == null) {
            return null;
        }
        return SensitiveVariableMasking.MASK;
    }

    /** Stored values (text) by name, still as text: {@link #shown(Map)} types and masks them. */
    private static Map<String, Object> asObjects(Map<String, String> values) {
        return new LinkedHashMap<>(values);
    }

    /**
     * A stored value as the scenario writes it: structure for a JSON object or array, a number or boolean when the
     * text is exactly how one is written (so it is stored as the same text again), text otherwise.
     */
    static Object typed(String text) {
        if (text == null) {
            return null;
        }
        var trimmed = text.strip();
        if (trimmed.isEmpty()) {
            return text;
        }
        var first = trimmed.charAt(0);
        if (first == '{' || first == '[' || first == '-' || Character.isDigit(first) || "true".equals(trimmed)
                || "false".equals(trimmed)) {
            try {
                JsonNode node = JSON.readTree(trimmed);
                if (node.isContainerNode()) {
                    return JSON.convertValue(node, new TypeReference<Object>() {
                    });
                }
                if ((node.isNumber() || node.isBoolean()) && node.toString().equals(text)) {
                    return JSON.convertValue(node, Object.class);
                }
            } catch (Exception notJson) {
                return text;
            }
        }
        return text;
    }

    private static Map<String, String> variables(List<Variable> variables) {
        var map = new LinkedHashMap<String, String>();
        if (variables != null) {
            for (var variable : variables) {
                if (variable != null && variable.name() != null) {
                    map.put(variable.name(), variable.value());
                }
            }
        }
        return map;
    }

    /** Without what the engine adds for a dispatch ({@code __http}, {@code __task}, a form's {@code formId}). */
    private static Map<String, String> withoutInternals(Map<String, String> variables) {
        var kept = new LinkedHashMap<String, String>();
        variables.forEach((name, value) -> {
            if (!name.startsWith("__") && !"formId".equals(name)) {
                kept.put(name, value);
            }
        });
        return kept;
    }

    // ---------------------------------------------------------------- the definition

    private void readDefinition() {
        try {
            if (process.getWorkflowDefinitionJson() != null && !process.getWorkflowDefinitionJson().isBlank()) {
                var definition = JsonSerializer.pojoFromJson(process.getWorkflowDefinitionJson(), WorkflowDefinition.class);
                if (definition != null && definition.steps() != null) {
                    definition.steps().forEach(step -> definitionSteps.put(step.id(), step));
                }
            }
        } catch (RuntimeException unreadable) {
            notes.add("the process's definition snapshot could not be read: steps are taken from their executions");
        }
        for (var execution : executions) {
            if (!definitionSteps.containsKey(execution.getStepId())) {
                var step = stepOf(execution);
                if (step != null) {
                    definitionSteps.put(execution.getStepId(), step);
                }
            }
        }
    }

    private final Map<String, Step> parsedSteps = new HashMap<>();

    private Step stepOf(StepExecution execution) {
        if (execution.getStepJson() == null) {
            return definitionSteps.get(execution.getStepId());
        }
        return parsedSteps.computeIfAbsent(execution.getId() + "|" + execution.getStepJson().hashCode(), key -> {
            try {
                return JsonSerializer.pojoFromJson(execution.getStepJson(), Step.class);
            } catch (RuntimeException e) {
                return definitionSteps.get(execution.getStepId());
            }
        });
    }

    private String fileName() {
        var key = process.getBusinessKey() != null && !process.getBusinessKey().isBlank()
                ? process.getBusinessKey() : process.getId().substring(0, Math.min(8, process.getId().length()));
        var name = (process.getWorkflowDefinitionId() + "-" + key).replaceAll("[^A-Za-z0-9._-]+", "-");
        return (name.length() > 120 ? name.substring(0, 120) : name) + ".yaml";
    }

    private static Map<String, Object> map(String key, Object value) {
        var map = new LinkedHashMap<String, Object>();
        map.put(key, value);
        return map;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        var line = text.strip().replaceAll("\\s+", " ");
        return line.length() > 120 ? line.substring(0, 117) + "…" : line;
    }
}
