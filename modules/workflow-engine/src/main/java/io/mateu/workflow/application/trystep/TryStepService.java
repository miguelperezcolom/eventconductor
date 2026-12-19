package io.mateu.workflow.application.trystep;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionExpander;
import io.mateu.workflow.application.services.DefinitionFileFormat;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.BuiltInTasks;
import io.mateu.workflow.domain.services.ExternalEventRenderer;
import io.mateu.workflow.domain.services.HttpRequestRenderer;
import io.mateu.workflow.domain.services.LlmRequestRenderer;
import io.mateu.workflow.domain.services.PollTaskRenderer;
import io.mateu.workflow.domain.services.TransformResolver;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.infra.config.EventDestinationsProperties;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationService;
import io.mateu.workflow.trial.TaskTrialOutcome;
import io.mateu.workflow.trial.TaskTrialRunner;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * "Try a step" — n8n's <em>execute node</em> loop for a definition being edited in the IDE
 * ({@code POST /workflow/api/try/step}): one step of a definition the caller sends, against sample variables
 * the caller sends, outside any process.
 *
 * <ul>
 *   <li>{@code render} — the definition validated as an import would, and what the step would send rendered
 *       with the engine's own renderers: the HTTP request (credentials named, never resolved; credential-like
 *       headers redacted), the LLM prompt, the event a PUBLISH_EVENT would publish, what a TRANSFORM writes,
 *       the inputs a RULE is evaluated with. No side effect of any kind.</li>
 *   <li>{@code execute} — only HTTP_CALL, LLM_CALL, TRANSFORM and RULE: the step really runs, synchronously,
 *       through the same handler a dispatched task reaches ({@link TaskTrialRunner}), so the worker's SSRF
 *       guard and credential host rules apply unchanged. No process, no outbox, no retry, no compensation:
 *       the response, the variables it would write and the duration come back, and nothing is kept.</li>
 * </ul>
 *
 * <p>Off unless {@code workflow.try.enabled}; then for an identified caller holding
 * {@code workflow.try.required-roles} (default: {@code workflow.security.operations.required-roles}; none
 * configured refuses everyone), within {@code workflow.try.rate-limit-per-minute} tries per caller.
 * {@code workflow.try.allow-unidentified} lets an engine without login (a local dev app) try steps without a
 * caller.
 *
 * <p>A polling trigger's call is a task like a step's ({@code http-poll@1}): {@link #tryPoll} renders its request
 * over a sample cursor and, in execute, runs it through the same {@link TaskTrialRunner} — answering the items the
 * poll would find, their ids and the next cursor, and starting nothing.
 *
 * <p>The definition is expanded as an import expands it ({@link WorkflowDefinitionExpander}s — connector
 * operations become their plain requests), so a step or a poll that names a connector operation is tried as it
 * will run.
 */
@Slf4j
public class TryStepService {

    /** What a caller asks for. */
    public enum Mode {
        RENDER, EXECUTE;

        static Mode of(String text) {
            if (text == null || text.isBlank()) {
                return RENDER;
            }
            try {
                return Mode.valueOf(text.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new TryStepException(TryStepException.Kind.INVALID, "mode must be render or execute, not '" + text + "'.");
            }
        }
    }

    /** How a try ended. */
    public enum Outcome {
        /** Rendered (mode render). */
        RENDERED,
        /** Executed and completed (mode execute). */
        COMPLETED,
        /** Could not be rendered, or executed and failed — as the step would have. */
        FAILED
    }

    /**
     * A try.
     *
     * @param definition the definition document: its text (YAML or JSON, as in the {@code .ec.yaml} file) or a JSON object
     * @param stepId     the step to try (steps inside an inline PROCESS body too)
     * @param variables  the sample variables, as a process would hold them (structured values are stored as JSON)
     * @param mode       {@code render} (default) or {@code execute}
     */
    public record TryStepRequest(Object definition, String stepId, Map<String, Object> variables, String mode) {
    }

    /**
     * The answer.
     *
     * @param rendered   what the step would send (null when it could not be rendered)
     * @param variables  execute: what the step would write to the process; TRANSFORM: also in render
     * @param removed    TRANSFORM: what it would remove
     * @param request    execute: the request as the worker sent it, credentials redacted
     * @param response   execute: what came back (an HTTP status, headers and body; a model's answer; a rule's match)
     * @param error      FAILED: why, as the process would have logged it
     * @param durationMs execute: how long the run took
     */
    public record TryStepResult(String stepId, String stepType, String mode, Outcome outcome,
                                Map<String, Object> rendered, Map<String, Object> variables, List<String> removed,
                                Map<String, Object> request, Map<String, Object> response, String error,
                                Long durationMs) {
    }

    /**
     * A try of a polling trigger's call.
     *
     * @param definition the definition document (as in {@link TryStepRequest})
     * @param triggerId  the polling trigger to try
     * @param cursor     the cursor to render the request with, as the previous poll would have left it (null: a first poll)
     * @param mode       {@code render} (default) or {@code execute}
     */
    public record TryPollRequest(Object definition, String triggerId, String cursor, String mode) {
    }

    /** The step types that may be executed: no side effect on a process, and no other system's state taken over. */
    static final Set<StepType> EXECUTABLE = Set.of(StepType.HTTP_CALL, StepType.LLM_CALL, StepType.TRANSFORM, StepType.RULE);
    /** The step types that can be rendered. */
    static final Set<StepType> RENDERABLE = Set.of(StepType.HTTP_CALL, StepType.LLM_CALL, StepType.TRANSFORM,
            StepType.RULE, StepType.PUBLISH_EVENT);

    static final String REDACTED = "••••";
    private static final Pattern SECRET_REFERENCE = Pattern.compile("^\\$\\{secret:[A-Za-z0-9_.-]+}$");
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final ObjectMapper YAML = new YAMLMapper().findAndRegisterModules();

    private final WorkflowDefinitionValidator validator;
    private final Supplier<List<TaskTrialRunner>> runners;
    private final EventDestinationsProperties destinations;
    private final boolean kafkaMode;
    private final boolean enabled;
    private final List<String> requiredRoles;
    private final boolean allowUnidentified;
    private final TryStepRateLimiter rateLimiter;
    private final Supplier<List<WorkflowDefinitionExpander>> expanders;
    private final Clock clock;

    public TryStepService(WorkflowDefinitionValidator validator, Supplier<List<TaskTrialRunner>> runners,
                          EventDestinationsProperties destinations, boolean kafkaMode, boolean enabled,
                          List<String> requiredRoles, boolean allowUnidentified, int rateLimitPerMinute, Clock clock) {
        this(validator, runners, List::of, destinations, kafkaMode, enabled, requiredRoles, allowUnidentified,
                rateLimitPerMinute, clock);
    }

    /** The same, with the import-time expanders opt-in modules contribute (connector operations). */
    public TryStepService(WorkflowDefinitionValidator validator, Supplier<List<TaskTrialRunner>> runners,
                          Supplier<List<WorkflowDefinitionExpander>> expanders,
                          EventDestinationsProperties destinations, boolean kafkaMode, boolean enabled,
                          List<String> requiredRoles, boolean allowUnidentified, int rateLimitPerMinute, Clock clock) {
        this.expanders = expanders == null ? List::of : expanders;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.validator = validator;
        this.runners = runners == null ? List::of : runners;
        this.destinations = destinations;
        this.kafkaMode = kafkaMode;
        this.enabled = enabled;
        this.requiredRoles = requiredRoles == null ? List.of()
                : requiredRoles.stream().filter(role -> role != null && !role.isBlank()).map(String::trim).toList();
        this.allowUnidentified = allowUnidentified;
        this.rateLimiter = new TryStepRateLimiter(rateLimitPerMinute, clock == null ? Clock.systemUTC() : clock);
        if (enabled) {
            log.warn("Try a step (POST /workflow/api/try/step) is ENABLED: callers holding {} can render and execute"
                    + " HTTP_CALL, LLM_CALL, TRANSFORM and RULE steps of definitions they send{}. Keep it to development"
                    + " and test engines.", this.requiredRoles.isEmpty() ? "(no role configured: nobody)" : this.requiredRoles,
                    allowUnidentified ? ", and so can any unidentified caller (workflow.try.allow-unidentified)" : "");
        }
    }

    /** Whether the endpoint is on ({@code workflow.try.enabled}). */
    public boolean enabled() {
        return enabled;
    }

    public TryStepResult tryStep(TryStepRequest request, AuthorizationContext caller) {
        admit(caller);
        if (request == null) {
            throw invalid("The request has no body.");
        }
        var mode = Mode.of(request.mode());
        var definition = definitionOf(request.definition());
        if (request.stepId() == null || request.stepId().isBlank()) {
            throw invalid("stepId is required.");
        }
        var step = find(definition.steps(), request.stepId().trim());
        if (step == null) {
            throw invalid("The definition has no step '" + request.stepId() + "'.");
        }
        var type = step.type();
        if (!RENDERABLE.contains(type)) {
            throw new TryStepException(TryStepException.Kind.UNSUPPORTED, "A " + type + " step cannot be tried: only"
                    + " HTTP_CALL, LLM_CALL, PUBLISH_EVENT, TRANSFORM and RULE steps (execute: not PUBLISH_EVENT).");
        }
        if (mode == Mode.EXECUTE && !EXECUTABLE.contains(type)) {
            throw new TryStepException(TryStepException.Kind.UNSUPPORTED, "A " + type + " step can be rendered but not"
                    + " executed: executing it would act on other systems' state. Execute is for HTTP_CALL, LLM_CALL,"
                    + " TRANSFORM and RULE.");
        }
        var variables = variablesOf(request.variables());
        InputLimits.checkNamedValues(variables, Variable::name, Variable::value, "a try");
        var executionId = "try-" + UUID.randomUUID();
        var process = Process.builder().id(executionId).businessKey(textOf(request.variables(), "businessKey"))
                .name(definition.name()).workflowDefinitionId(definition.id())
                .workflowDefinitionVersion(definition.version()).workflowDefinitionJson(json(definition))
                .variables(variables).build();
        return switch (type) {
            case HTTP_CALL -> http(step, process, executionId, mode);
            case LLM_CALL -> llm(step, process, executionId, mode);
            case TRANSFORM -> transform(step, process, executionId, mode);
            case RULE -> rule(step, process, executionId, mode);
            case PUBLISH_EVENT -> event(step, process, executionId);
            default -> throw new IllegalStateException(type.name());
        };
    }

    /**
     * Renders, or executes, the call of polling trigger {@code triggerId}: the request as {@code http-poll@1} would
     * make it, over {@code {cursor, lastRunAt: null, now}}; execute runs it through the HTTP worker's poll handler and
     * answers {@code __pollResult} — the items found ({@code {id, data}}), the next cursor, whether the list was cut —
     * without recording anything as seen and without starting a process.
     */
    public TryStepResult tryPoll(TryPollRequest request, AuthorizationContext caller) {
        admit(caller);
        if (request == null) {
            throw invalid("The request has no body.");
        }
        var mode = Mode.of(request.mode());
        var definition = definitionOf(request.definition());
        if (request.triggerId() == null || request.triggerId().isBlank()) {
            throw invalid("triggerId is required.");
        }
        var trigger = definition.triggers() == null ? null : definition.triggers().stream()
                .filter(candidate -> candidate != null && request.triggerId().trim().equals(candidate.id()))
                .findFirst().orElse(null);
        if (trigger == null) {
            throw invalid("The definition has no trigger '" + request.triggerId() + "'.");
        }
        if (!trigger.polls()) {
            throw new TryStepException(TryStepException.Kind.UNSUPPORTED, "Trigger '" + trigger.id() + "' is fed by"
                    + " the events of a destination, not by a poll: publish a sample event to try it.");
        }
        var modeName = mode.name().toLowerCase(Locale.ROOT);
        String task;
        try {
            task = PollTaskRenderer.render(trigger.poll(),
                    PollTaskRenderer.context(request.cursor(), null, clock.instant()), request.cursor(),
                    io.mateu.workflow.analysis.PollTriggerRules.MAX_ITEMS);
        } catch (RuntimeException e) {
            return new TryStepResult(trigger.id(), "POLL", modeName, Outcome.FAILED, null, null, null, null, null,
                    "the poll request could not be rendered: " + e.getMessage(), null);
        }
        var parsed = parse(task);
        var rendered = new LinkedHashMap<String, Object>(parsed);
        rendered.put("request", httpView(mapOrNull(parsed.get("request"))));
        if (mode == Mode.RENDER) {
            return new TryStepResult(trigger.id(), "POLL", "render", Outcome.RENDERED, rendered, null, null, null,
                    null, null, null);
        }
        var executionId = "try-" + UUID.randomUUID();
        var definitionId = definition.id() == null || definition.id().isBlank() ? "try" : definition.id();
        return run(trigger.id(), "POLL", definitionId, executionId, rendered, PollTaskRenderer.TASK_ID,
                List.of(new io.mateu.workflow.dtos.Variable(PollTaskRenderer.VARIABLE, task)));
    }

    /** On, an authorised caller, within the rate limit. */
    private void admit(AuthorizationContext caller) {
        if (!enabled) {
            throw new TryStepException(TryStepException.Kind.DISABLED,
                    "Trying a step is disabled. Set workflow.try.enabled=true on a development or test engine.");
        }
        authorize(caller);
        var retryAfter = rateLimiter.acquire(caller == null || caller.subject() == null ? "(unidentified)" : caller.subject());
        if (retryAfter > 0) {
            throw new TryStepException(TryStepException.Kind.RATE_LIMITED,
                    "Too many tries: the budget of workflow.try.rate-limit-per-minute is spent; try again in "
                            + retryAfter + " s.", retryAfter);
        }
    }

    private void authorize(AuthorizationContext caller) {
        if (caller == null || caller.subject() == null) {
            if (allowUnidentified) {
                return;
            }
            throw new TryStepException(TryStepException.Kind.FORBIDDEN, "Trying a step needs an identified caller"
                    + " holding workflow.try.required-roles (an API key alone identifies nobody).");
        }
        if (requiredRoles.isEmpty()) {
            throw new TryStepException(TryStepException.Kind.FORBIDDEN, "Trying a step is refused until"
                    + " workflow.try.required-roles (or workflow.security.operations.required-roles) names a role.");
        }
        var decision = FlowAuthorizationService.authorize(caller, List.of(), requiredRoles);
        if (!decision.allowed()) {
            throw new TryStepException(TryStepException.Kind.FORBIDDEN, "Trying a step needs the role(s) "
                    + decision.missingRoles() + ".");
        }
    }

    // ── per step type ────────────────────────────────────────────────────────────────────────────

    private TryStepResult http(Step step, Process process, String executionId, Mode mode) {
        String request;
        try {
            request = HttpRequestRenderer.render(step, process, executionId);
        } catch (RuntimeException e) {
            return renderFailed(step, mode, "the HTTP request could not be rendered: " + e.getMessage());
        }
        var rendered = httpView(parse(request));
        if (mode == Mode.RENDER) {
            return rendered(step, rendered, null, null);
        }
        return execute(step, process, executionId, rendered, HttpRequestRenderer.TASK_ID,
                new Variable(HttpRequestRenderer.REQUEST_VARIABLE, request));
    }

    private TryStepResult llm(Step step, Process process, String executionId, Mode mode) {
        String request;
        try {
            request = LlmRequestRenderer.render(step, process, executionId);
        } catch (RuntimeException e) {
            return renderFailed(step, mode, "the LLM prompt could not be rendered: " + e.getMessage());
        }
        var rendered = parse(request);
        if (mode == Mode.RENDER) {
            return rendered(step, rendered, null, null);
        }
        return execute(step, process, executionId, rendered, LlmRequestRenderer.TASK_ID,
                new Variable(LlmRequestRenderer.REQUEST_VARIABLE, request));
    }

    private TryStepResult rule(Step step, Process process, String executionId, Mode mode) {
        if (step.ruleId() == null || step.ruleId().isBlank()) {
            return renderFailed(step, mode, "the RULE step has no ruleId.");
        }
        var rendered = new LinkedHashMap<String, Object>();
        rendered.put("ruleId", step.ruleId());
        rendered.put("inputs", asMap(process.getVariables()));
        if (mode == Mode.RENDER) {
            return rendered(step, rendered, null, null);
        }
        return execute(step, process, executionId, rendered, BuiltInTasks.taskIdOf(StepType.RULE),
                new Variable("ruleId", step.ruleId()));
    }

    private TryStepResult transform(Step step, Process process, String executionId, Mode mode) {
        long started = System.nanoTime();
        var result = TransformResolver.resolve(step, process, executionId);
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        if (result.error() != null) {
            return renderFailed(step, mode, result.error());
        }
        var written = asMap(result.written());
        var rendered = new LinkedHashMap<String, Object>();
        rendered.put("set", written);
        rendered.put("unset", result.removed());
        if (mode == Mode.RENDER) {
            return rendered(step, rendered, written, result.removed());
        }
        // Nothing leaves the engine: executing a TRANSFORM is computing it, as the step-over would.
        return new TryStepResult(step.id(), step.type().name(), "execute", Outcome.COMPLETED, rendered, written,
                result.removed(), null, null, null, elapsed);
    }

    private TryStepResult event(Step step, Process process, String executionId) {
        try {
            var event = ExternalEventRenderer.render(step, process, executionId, destinations, kafkaMode);
            var rendered = new LinkedHashMap<String, Object>();
            rendered.put("destination", event.destination());
            rendered.put("type", event.eventType());
            rendered.put("key", event.key());
            rendered.put("format", event.format());
            rendered.put("payload", parsedOrText(event.data()));
            return rendered(step, rendered, null, null);
        } catch (RuntimeException e) {
            return renderFailed(step, Mode.RENDER, "the event could not be rendered: " + e.getMessage());
        }
    }

    /** Runs the step's task through the handler a dispatched task would reach, and keeps nothing. */
    private TryStepResult execute(Step step, Process process, String executionId, Map<String, Object> rendered,
                                  String taskId, Variable request) {
        var taskVariables = new ArrayList<io.mateu.workflow.dtos.Variable>();
        for (var variable : process.getVariables()) {
            if (!request.name().equals(variable.name())) {
                taskVariables.add(new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()));
            }
        }
        taskVariables.add(new io.mateu.workflow.dtos.Variable(request.name(), request.value()));
        return run(step.id(), step.type().name(), process.getWorkflowDefinitionId(), executionId, rendered, taskId,
                taskVariables);
    }

    /** Runs a task through the handler a dispatched task would reach, and keeps nothing. */
    private TryStepResult run(String id, String type, String definitionId, String executionId,
                              Map<String, Object> rendered, String taskId,
                              List<io.mateu.workflow.dtos.Variable> taskVariables) {
        var runner = runners.get().stream().filter(candidate -> candidate.serves(taskId)).findFirst()
                .orElseThrow(() -> new TryStepException(TryStepException.Kind.NOT_SERVED, "No handler for task '"
                        + taskId + "' runs in this engine, so a " + type + " cannot be executed here (its"
                        + " workers run elsewhere). Render works; execute needs the built-in workers"
                        + " (builtin-workers / rule-runtime) on this engine's classpath."));
        var task = new TaskExecutionRequested(executionId, null, definitionId, id, taskId, taskVariables, 1);
        long started = System.nanoTime();
        TaskTrialOutcome outcome;
        try {
            outcome = runner.run(task);
        } catch (RuntimeException e) {
            outcome = TaskTrialOutcome.failed(e.toString(), List.of(), Map.of());
        }
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        var written = new LinkedHashMap<String, Object>();
        outcome.variables().forEach(variable -> written.put(variable.name(), parsedOrText(variable.value())));
        return new TryStepResult(id, type, "execute",
                outcome.completed() ? Outcome.COMPLETED : Outcome.FAILED, rendered, written, null,
                mapOrNull(outcome.observed().get("request")), mapOrNull(outcome.observed().get("response")),
                outcome.reason(), elapsed);
    }

    private static TryStepResult rendered(Step step, Map<String, Object> rendered, Map<String, Object> variables,
                                          List<String> removed) {
        return new TryStepResult(step.id(), step.type().name(), "render", Outcome.RENDERED, rendered, variables,
                removed, null, null, null, null);
    }

    private static TryStepResult renderFailed(Step step, Mode mode, String error) {
        return new TryStepResult(step.id(), step.type().name(), mode.name().toLowerCase(Locale.ROOT), Outcome.FAILED,
                null, null, null, null, null, error, null);
    }

    // ── the definition ───────────────────────────────────────────────────────────────────────────

    /** Parsed and validated as an import validates it: the schema on the document as written, then the invariants. */
    private WorkflowDefinition definitionOf(Object source) {
        JsonNode document;
        try {
            if (source instanceof String text) {
                InputLimits.checkText(text, "the definition");
                var bytes = text.getBytes(StandardCharsets.UTF_8);
                document = (DefinitionFileFormat.isYaml("try.ec", bytes) ? YAML : JSON).readTree(bytes);
            } else if (source instanceof Map<?, ?>) {
                document = JSON.valueToTree(source);
                InputLimits.checkText(document.toString(), "the definition");
            } else {
                throw invalid("definition is required: the definition's text (YAML or JSON) or a JSON object.");
            }
        } catch (java.io.IOException e) {
            throw invalid("The definition is not valid YAML or JSON: " + e.getMessage());
        }
        if (document == null || !document.isObject()) {
            throw invalid("The definition is not a workflow definition document.");
        }
        try {
            validator.validateSource(document, "try a step");
            var definition = JSON.treeToValue(document, WorkflowDefinition.class);
            if (definition.steps() == null || definition.steps().isEmpty()) {
                throw invalid("The definition has no steps.");
            }
            var id = definition.id() == null || definition.id().isBlank() ? "try" : definition.id();
            // Expanded as an import expands it: a connector operation is tried as the plain request it becomes.
            definition = WorkflowDefinitionExpander.expandAll(definition, expanders.get().stream());
            definition = definition.withSteps(definition.steps().stream()
                    .map(step -> step.withWorkflowDefinitionId(id)).toList());
            definition.checkInvariants();
            return definition;
        } catch (TryStepException e) {
            throw e;
        } catch (WorkflowDefinitionValidator.WorkflowDefinitionValidationException | IllegalStateException
                 | IllegalArgumentException e) {
            throw invalid(e.getMessage());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw invalid("The definition could not be read: " + e.getOriginalMessage());
        }
    }

    /** A step by id, depth first through inline PROCESS bodies. */
    static Step find(List<Step> steps, String id) {
        if (steps == null) {
            return null;
        }
        for (var step : steps) {
            if (step == null) {
                continue;
            }
            if (id.equals(step.id())) {
                return step;
            }
            var inner = find(step.steps(), id);
            if (inner != null) {
                return inner;
            }
        }
        return null;
    }

    // ── views ────────────────────────────────────────────────────────────────────────────────────

    /**
     * The rendered HTTP request as a developer may see it: the engine renders no credential (only the names of
     * the connection and auth, and {@code ${secret:…}} references), but a header the definition wrote under a
     * credential-like name is redacted anyway, and an inline auth block shows only its references.
     */
    static Map<String, Object> httpView(Map<String, Object> request) {
        var view = new LinkedHashMap<>(request);
        view.remove("idempotencyKey");
        if (request.get("headers") instanceof Map<?, ?> headers) {
            var shown = new LinkedHashMap<String, Object>();
            headers.forEach((name, value) -> shown.put(String.valueOf(name),
                    sensitiveHeader(String.valueOf(name)) ? REDACTED : value));
            view.put("headers", shown);
        }
        var auth = request.get("auth");
        if (auth instanceof Map<?, ?> block) {
            var shown = new LinkedHashMap<String, Object>();
            block.forEach((name, value) -> {
                var key = String.valueOf(name);
                shown.put(key, "type".equals(key) || "credential".equals(key) || "header".equals(key)
                        || "in".equals(key) || "scope".equals(key)
                        || (value instanceof String text && SECRET_REFERENCE.matcher(text).matches()) ? value : REDACTED);
            });
            view.put("auth", shown);
        } else if (auth instanceof String profile) {
            view.put("auth", Map.of("profile", profile));
        }
        if (auth != null) {
            view.put("authApplied", "by the worker at call time; the credential itself is never shown");
        }
        return view;
    }

    static boolean sensitiveHeader(String name) {
        var lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return lower.equals("authorization") || lower.equals("proxy-authorization") || lower.equals("cookie")
                || lower.contains("api-key") || lower.contains("apikey") || lower.contains("token")
                || lower.contains("secret") || lower.contains("password") || lower.contains("signature");
    }

    private static Map<String, Object> parse(String json) {
        try {
            return JSON.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("A rendered request is not JSON", e);
        }
    }

    private static Map<String, Object> asMap(List<Variable> variables) {
        var map = new LinkedHashMap<String, Object>();
        if (variables != null) {
            variables.forEach(variable -> map.put(variable.name(), parsedOrText(variable.value())));
        }
        return map;
    }

    /** A value as a process holds it, shown as structure when it is a JSON object or array. */
    static Object parsedOrText(String value) {
        if (value == null) {
            return null;
        }
        var trimmed = value.strip();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                return io.mateu.workflow.json.WholeJson.read(trimmed);
            } catch (com.fasterxml.jackson.core.JsonProcessingException notJson) {
                return value;
            }
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOrNull(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    /** Sample variables as a process stores them: text as is, numbers and booleans as text, structure as JSON. */
    static List<Variable> variablesOf(Map<String, Object> variables) {
        var list = new ArrayList<Variable>();
        if (variables == null) {
            return list;
        }
        variables.forEach((name, value) -> {
            if (name == null || name.isBlank()) {
                throw invalid("A variable has no name.");
            }
            list.add(new Variable(name, textOf(value)));
        });
        return list;
    }

    private static String textOf(Map<String, Object> variables, String name) {
        return variables == null ? null : textOf(variables.get(name));
    }

    private static String textOf(Object value) {
        if (value == null || value instanceof String) {
            return (String) value;
        }
        if (value instanceof java.math.BigDecimal decimal) {
            return decimal.toPlainString();
        }
        if (value instanceof Number || value instanceof Boolean) {
            return String.valueOf(value);
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return String.valueOf(value);
        }
    }

    private static String json(WorkflowDefinition definition) {
        try {
            return JSON.writeValueAsString(definition);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return null;
        }
    }

    private static TryStepException invalid(String message) {
        return new TryStepException(TryStepException.Kind.INVALID, message);
    }
}
