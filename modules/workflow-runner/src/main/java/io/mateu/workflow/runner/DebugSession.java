package io.mateu.workflow.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.template.Templates;
import io.mateu.workflow.test.WorkflowTestRuntime;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The debug adapter of a local run (see {@code DEBUG-PROTOCOL.md}): one DAP client over a socket, breakpoints on
 * steps, stepping from step to step, the process's variables to look at and change.
 *
 * <p>Two threads. The client's requests are read on a thread of their own. The run — the engine — is the run's main
 * thread, and it is the one that stops: a step about to run is seen by {@link #stepChanged} on that thread, inside
 * the engine's own call, and when it must stop there it waits — and, while it waits, carries out what the client
 * asks of the engine's state (a stack, variables, an edit, an expression), so nothing touches the engine from the
 * client's thread.
 */
final class DebugSession implements RunListener {

    /** A breakpoint on a step: of one definition (a line in its file) or of any (a function breakpoint, by step id). */
    record Breakpoint(int id, String definitionId, String stepId, String condition, String hitCondition,
                      AtomicInteger hits, boolean function) {
    }

    private record Stop(int threadId, String processId, String executionId) {
    }

    private record Frame(String processId, String executionId) {
    }

    private enum Mode { RUN, PAUSE, NEXT, IN, OUT }

    private static final Set<StepExecutionStatus> ABOUT_TO_RUN = EnumSet.of(StepExecutionStatus.CREATED,
            StepExecutionStatus.PENDING, StepExecutionStatus.RUNNING);

    private final ServerSocket server;
    private volatile Dap dap;
    private volatile Socket socket;
    private final CountDownLatch configured = new CountDownLatch(1);
    private final CountDownLatch connected = new CountDownLatch(1);

    /** Definition files and where their steps are, by definition id and by file. */
    private final Map<String, StepLines> linesByDefinition = new ConcurrentHashMap<>();
    private final Map<Path, String> definitionByFile = new ConcurrentHashMap<>();

    private volatile Map<Path, List<Breakpoint>> lineBreakpoints = Map.of();
    private volatile List<Breakpoint> functionBreakpoints = List.of();
    private volatile boolean breakOnFailure;
    private final AtomicInteger breakpointIds = new AtomicInteger();
    private volatile boolean noDebug;

    private volatile Mode mode = Mode.RUN;
    private volatile String modeProcessId;
    private volatile boolean terminateRequested;
    private volatile boolean resume;
    private volatile Stop stopped;
    private final BlockingQueue<Runnable> onMain = new LinkedBlockingQueue<>();

    private final Map<String, Integer> threads = new ConcurrentHashMap<>();
    private final Map<Integer, String> threadNames = new ConcurrentHashMap<>();
    private final AtomicInteger threadIds = new AtomicInteger();

    private final AtomicInteger references = new AtomicInteger();
    private final Map<Integer, Frame> frames = new ConcurrentHashMap<>();
    private final Map<Integer, Supplier<ArrayNode>> containers = new ConcurrentHashMap<>();
    private final Map<Integer, String> processVariableScopes = new ConcurrentHashMap<>();

    private volatile WorkflowTestRuntime runtime;
    private volatile ProcessRepository processes;
    private volatile StepExecutionRepository executions;
    private volatile Steps steps;
    private final LineSource.Merged input;

    private DebugSession(ServerSocket server, LineSource.Merged input) {
        this.server = server;
        this.input = input;
    }

    /** Starts accepting the one client on {@code server}, on a thread of its own. */
    static DebugSession listen(ServerSocket server, LineSource.Merged input, Map<Path, String> definitionFiles) {
        var session = new DebugSession(server, input);
        definitionFiles.forEach((file, definitionId) -> {
            var normalized = normalize(file);
            session.definitionByFile.put(normalized, definitionId);
            session.linesByDefinition.put(definitionId, StepLines.of(normalized));
        });
        var thread = new Thread(session::serve, "eventconductor-dap");
        thread.setDaemon(true);
        thread.start();
        return session;
    }

    /** The engine, once it has booted: what stops and what is shown come from it. */
    void attach(WorkflowTestRuntime runtime, ProcessRepository processes, StepExecutionRepository executions, Steps steps) {
        this.runtime = runtime;
        this.processes = processes;
        this.executions = executions;
        this.steps = steps;
    }

    /** Waits for the client's {@code configurationDone}: false when it went away first. */
    boolean awaitConfiguration() {
        try {
            configured.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return !terminateRequested;
    }

    boolean terminateRequested() {
        return terminateRequested;
    }

    /** Console output, mirrored to the client as {@code output} events. */
    void output(String text, String category) {
        var dap = this.dap;
        if (dap != null && !text.isEmpty()) {
            dap.event("output", object().put("category", category).put("output", text));
        }
    }

    /** The run is over: {@code exited} with its code, {@code terminated}, and the connection closed. */
    void finish(int exitCode) {
        var dap = this.dap;
        if (dap != null) {
            dap.event("exited", object().put("exitCode", exitCode));
            dap.event("terminated", object());
        }
        try {
            if (socket != null) {
                socket.close();
            }
            server.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }

    // ---------------------------------------------------------------- the client's thread

    private void serve() {
        try {
            socket = server.accept();
            dap = new Dap(socket.getInputStream(), socket.getOutputStream());
            connected.countDown();
            for (JsonNode message; (message = dap.read()) != null; ) {
                if ("request".equals(message.path("type").asText())) {
                    try {
                        handle(message);
                    } catch (RuntimeException e) {
                        dap.respond(message, false, String.valueOf(e.getMessage()), null);
                    }
                }
            }
        } catch (IOException gone) {
            // the client went away
        } finally {
            requestTermination();
        }
    }

    private void handle(JsonNode request) {
        var arguments = request.path("arguments");
        switch (request.path("command").asText()) {
            case "initialize" -> {
                var capabilities = object()
                        .put("supportsConfigurationDoneRequest", true)
                        .put("supportsFunctionBreakpoints", true)
                        .put("supportsConditionalBreakpoints", true)
                        .put("supportsHitConditionalBreakpoints", true)
                        .put("supportsEvaluateForHovers", true)
                        .put("supportsSetVariable", true)
                        .put("supportsTerminateRequest", true);
                capabilities.putArray("exceptionBreakpointFilters").addObject()
                        .put("filter", "failure").put("label", "Step failures").put("default", false)
                        .put("description", "Stop when a step fails, before it is retried or compensated");
                dap.respond(request, true, null, capabilities);
                dap.event("initialized", null);
            }
            case "launch", "attach" -> {
                noDebug = arguments.path("noDebug").asBoolean(false);
                dap.respond(request, true, null, null);
            }
            case "setBreakpoints" -> dap.respond(request, true, null, setBreakpoints(arguments));
            case "setFunctionBreakpoints" -> dap.respond(request, true, null, setFunctionBreakpoints(arguments));
            case "setExceptionBreakpoints" -> {
                var on = false;
                for (var filter : arguments.path("filters")) {
                    on |= "failure".equals(filter.asText());
                }
                breakOnFailure = on;
                dap.respond(request, true, null, object().set("breakpoints", Json.JSON.createArrayNode()));
            }
            case "configurationDone" -> {
                dap.respond(request, true, null, null);
                configured.countDown();
            }
            case "threads" -> {
                var list = Json.JSON.createArrayNode();
                threads.forEach((processId, id) -> list.addObject().put("id", id).put("name", threadName(processId, id)));
                if (list.isEmpty()) {
                    list.addObject().put("id", 1).put("name", "workflow");
                }
                dap.respond(request, true, null, object().set("threads", list));
            }
            case "stackTrace" -> dap.respond(request, true, null, whenStopped(() -> stackTrace(arguments.path("threadId").asInt()),
                    () -> object().put("totalFrames", 0).set("stackFrames", Json.JSON.createArrayNode())));
            case "scopes" -> dap.respond(request, true, null, whenStopped(() -> scopes(arguments.path("frameId").asInt()),
                    () -> object().set("scopes", Json.JSON.createArrayNode())));
            case "variables" -> {
                var container = containers.get(arguments.path("variablesReference").asInt());
                dap.respond(request, true, null, object().set("variables", container == null
                        ? Json.JSON.createArrayNode() : whenStopped(container::get, Json.JSON::createArrayNode)));
            }
            case "setVariable" -> dap.respond(request, true, null, onMain(() -> setVariable(arguments)));
            case "evaluate" -> evaluate(request, arguments);
            case "continue" -> {
                go(Mode.RUN, null);
                dap.respond(request, true, null, object().put("allThreadsContinued", true));
            }
            case "next" -> {
                var stop = stopped;
                go(Mode.NEXT, stop == null ? null : stop.processId());
                dap.respond(request, true, null, null);
            }
            case "stepIn" -> {
                go(Mode.IN, null);
                dap.respond(request, true, null, null);
            }
            case "stepOut" -> {
                var stop = stopped;
                var parent = stop == null ? null : onMain(() -> parentOf(stop.processId()));
                go(parent == null ? Mode.RUN : Mode.OUT, parent);
                dap.respond(request, true, null, null);
            }
            case "pause" -> {
                if (stopped == null) {
                    mode = Mode.PAUSE;
                }
                dap.respond(request, true, null, null);
            }
            case "terminate", "disconnect" -> {
                dap.respond(request, true, null, null);
                requestTermination();
            }
            default -> dap.respond(request, false, "Not supported: " + request.path("command").asText(), null);
        }
    }

    private ObjectNode setBreakpoints(JsonNode arguments) {
        var path = arguments.path("source").path("path").asText(null);
        var result = Json.JSON.createArrayNode();
        var file = path == null ? null : normalize(Path.of(path));
        var definitionId = file == null ? null : definitionByFile.get(file);
        var lines = definitionId == null ? (file == null ? null : StepLines.of(file)) : linesByDefinition.get(definitionId);
        var set = new ArrayList<Breakpoint>();
        for (var requested : arguments.path("breakpoints")) {
            var line = requested.path("line").asInt();
            var place = lines == null ? Optional.<StepLines.Place>empty() : lines.at(line);
            var answer = result.addObject();
            if (place.isEmpty()) {
                answer.put("verified", false).put("line", line).put("message", definitionId == null
                        ? "Not a definition of this run" : "No step on this line");
                continue;
            }
            var breakpoint = new Breakpoint(breakpointIds.incrementAndGet(), definitionId, place.get().stepId(),
                    text(requested, "condition"), text(requested, "hitCondition"), new AtomicInteger(), false);
            set.add(breakpoint);
            answer.put("id", breakpoint.id()).put("verified", definitionId != null).put("line", place.get().idLine());
            if (definitionId == null) {
                answer.put("message", "Not a definition of this run");
            }
        }
        if (file != null) {
            var all = new LinkedHashMap<>(lineBreakpoints);
            all.put(file, definitionId == null ? List.of() : List.copyOf(set));
            lineBreakpoints = Map.copyOf(all);
        }
        return object().set("breakpoints", result);
    }

    private ObjectNode setFunctionBreakpoints(JsonNode arguments) {
        var result = Json.JSON.createArrayNode();
        var set = new ArrayList<Breakpoint>();
        for (var requested : arguments.path("breakpoints")) {
            var stepId = requested.path("name").asText("").strip();
            var known = linesByDefinition.values().stream().anyMatch(lines -> lines.lineOf(stepId) > 0);
            var breakpoint = new Breakpoint(breakpointIds.incrementAndGet(), null, stepId,
                    text(requested, "condition"), text(requested, "hitCondition"), new AtomicInteger(), true);
            set.add(breakpoint);
            var answer = result.addObject().put("id", breakpoint.id()).put("verified", known);
            if (!known) {
                answer.put("message", "No step '" + stepId + "' in this run's definitions");
            }
        }
        functionBreakpoints = List.copyOf(set);
        return object().set("breakpoints", result);
    }

    private void evaluate(JsonNode request, JsonNode arguments) {
        var expression = arguments.path("expression").asText("");
        if ("repl".equals(arguments.path("context").asText()) && input.waiting()) {
            input.feed(expression);
            dap.respond(request, true, null, object().put("result", "↵ answered").put("variablesReference", 0));
            return;
        }
        if (stopped == null) {
            dap.respond(request, false, input.waiting() ? "The run is waiting for an answer: type it in the REPL"
                    : "Not stopped at a step", null);
            return;
        }
        var frame = frames.get(arguments.path("frameId").asInt());
        var processId = frame != null ? frame.processId() : stopped.processId();
        dap.respond(request, true, null, onMain(() -> {
            Object value;
            try {
                var template = expression.contains("${") ? expression : "${" + expression + "}";
                value = Templates.render(template, expressionContext(processId));
            } catch (Templates.TemplateException | IllegalArgumentException e) {
                throw new IllegalArgumentException(e.getMessage());
            }
            var shown = shown(value);
            return object().put("result", shown.text()).put("variablesReference", shown.reference());
        }));
    }

    private ObjectNode setVariable(JsonNode arguments) {
        var processId = processVariableScopes.get(arguments.path("variablesReference").asInt());
        if (processId == null) {
            throw new IllegalArgumentException("Only the process's variables can be changed");
        }
        var name = arguments.path("name").asText();
        var typed = Json.typed(arguments.path("value").asText(""));
        var text = typed instanceof String string ? string : Json.write(typed);
        var process = processes.findById(processId).orElseThrow();
        process.updateVariables(List.of(new Variable(name, text)));
        var shown = shown(Json.typed(text));
        return object().put("value", shown.text()).put("variablesReference", shown.reference());
    }

    private void go(Mode next, String processId) {
        modeProcessId = processId;
        mode = next;
        resume = true;
    }

    private void requestTermination() {
        terminateRequested = true;
        resume = true;
        configured.countDown();
        // A prompt waiting at the console is answered: stop.
        if (input.waiting()) {
            input.feed(":abort");
        }
    }

    /** {@code task} on the run's thread while it is stopped; {@code otherwise} when it is not. */
    private <T> T whenStopped(Callable<T> task, Supplier<T> otherwise) {
        return stopped == null ? otherwise.get() : onMain(task);
    }

    private <T> T onMain(Callable<T> task) {
        if (stopped == null) {
            throw new IllegalStateException("Not stopped at a step");
        }
        var future = new FutureTask<>(task);
        onMain.add(future);
        try {
            return future.get(30, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof RuntimeException runtime ? runtime : new IllegalStateException(e.getCause());
        } catch (Exception e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- the run's thread

    @Override
    public void stepChanged(StepExecution execution, StepExecutionStatus previous, Duration elapsed) {
        var dap = this.dap;
        if (dap == null) {
            return;
        }
        var thread = threadOf(execution.getProcessId());
        var definitionId = definitionOf(execution);
        dap.event("eventconductor.step", object().put("threadId", thread).put("processId", execution.getProcessId())
                .put("definitionId", definitionId).put("stepId", execution.getStepId())
                .put("status", execution.getStatus().name()).put("stopped", false));
        if (noDebug || terminateRequested || !execution.isRunOfItsStep()) {
            return;
        }
        var status = execution.getStatus();
        // The engine creates every step's execution (CREATED) when the process starts; a step runs when its
        // execution leaves CREATED — to PENDING / RUNNING for work it dispatches, straight to an end for a step the
        // engine does itself (START, CHOICE, JOIN …), which then has just run.
        var activated = (previous == null || previous == StepExecutionStatus.CREATED)
                && status != StepExecutionStatus.CREATED && status != StepExecutionStatus.CANCELLED;
        if (activated) {
            String reason = switch (mode) {
                case PAUSE -> "pause";
                case IN -> "step";
                case NEXT, OUT -> execution.getProcessId().equals(modeProcessId) ? "step" : null;
                case RUN -> null;
            };
            var hit = reason == null ? hits(execution, definitionId) : List.<Breakpoint>of();
            if (reason == null && !hit.isEmpty()) {
                reason = hit.getFirst().function() ? "function breakpoint" : "breakpoint";
            }
            if (reason != null) {
                stop(execution, thread, definitionId, reason, label(execution)
                        + (ABOUT_TO_RUN.contains(status) ? " is about to run" : " has run (" + status + ")"),
                        hit.stream().map(Breakpoint::id).toList());
            }
        } else if (breakOnFailure && previous != null && previous != status
                && (status == StepExecutionStatus.ERROR || status == StepExecutionStatus.AWAITING_RETRY)) {
            stop(execution, thread, definitionId, "exception", label(execution) + " failed", List.of());
        }
    }

    private List<Breakpoint> hits(StepExecution execution, String definitionId) {
        var matching = new ArrayList<Breakpoint>();
        lineBreakpoints.values().forEach(list -> list.stream()
                .filter(breakpoint -> breakpoint.stepId().equals(execution.getStepId())
                        && breakpoint.definitionId().equals(definitionId))
                .forEach(matching::add));
        functionBreakpoints.stream().filter(breakpoint -> breakpoint.stepId().equals(execution.getStepId()))
                .forEach(matching::add);
        return matching.stream().filter(breakpoint -> holds(breakpoint, execution)).toList();
    }

    private boolean holds(Breakpoint breakpoint, StepExecution execution) {
        if (breakpoint.condition() != null) {
            try {
                var value = Templates.render("${" + breakpoint.condition() + "}",
                        expressionContext(execution.getProcessId()));
                if (!(Boolean.TRUE.equals(value) || "true".equals(value))) {
                    return false;
                }
            } catch (RuntimeException unreadable) {
                output("  (breakpoint condition '" + breakpoint.condition() + "' does not evaluate: "
                        + unreadable.getMessage() + ")\n", "stderr");
                return false;
            }
        }
        var hits = breakpoint.hits().incrementAndGet();
        return hitConditionHolds(breakpoint.hitCondition(), hits);
    }

    /**
     * The process's variables for an expression typed in the debugger: JSON values as structure (as a scenario's
     * {@code when} reads them), so {@code guest.name} works on a variable holding an object.
     */
    private Map<String, Object> expressionContext(String processId) {
        var context = new LinkedHashMap<String, Object>();
        processes.findById(processId).ifPresent(process -> process.getVariables()
                .forEach(variable -> context.put(variable.name(), Json.typedText(variable.value()))));
        return context;
    }

    static boolean hitConditionHolds(String condition, int hits) {
        if (condition == null || condition.isBlank()) {
            return true;
        }
        var text = condition.replace(" ", "");
        try {
            if (text.startsWith(">=")) return hits >= Integer.parseInt(text.substring(2));
            if (text.startsWith(">")) return hits > Integer.parseInt(text.substring(1));
            if (text.startsWith("==")) return hits == Integer.parseInt(text.substring(2));
            if (text.startsWith("%")) return hits % Integer.parseInt(text.substring(1)) == 0;
            return hits == Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private void stop(StepExecution execution, int thread, String definitionId, String reason, String description,
                      List<Integer> hitIds) {
        stopped = new Stop(thread, execution.getProcessId(), execution.getId());
        mode = Mode.RUN;
        resume = false;
        var body = object().put("reason", reason).put("threadId", thread).put("description", description)
                .put("allThreadsStopped", true);
        if (!hitIds.isEmpty()) {
            var ids = body.putArray("hitBreakpointIds");
            hitIds.forEach(ids::add);
        }
        dap.event("stopped", body);
        dap.event("eventconductor.step", object().put("threadId", thread).put("processId", execution.getProcessId())
                .put("definitionId", definitionId).put("stepId", execution.getStepId())
                .put("status", execution.getStatus().name()).put("stopped", true));
        try {
            while (!resume && !terminateRequested) {
                var task = onMain.poll(100, TimeUnit.MILLISECONDS);
                if (task != null) {
                    task.run();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            for (Runnable task; (task = onMain.poll()) != null; ) {
                task.run();
            }
            stopped = null;
            frames.clear();
            containers.clear();
            processVariableScopes.clear();
        }
    }

    private int threadOf(String processId) {
        return threads.computeIfAbsent(processId, id -> {
            var thread = threadIds.incrementAndGet();
            var name = processes == null ? id : processes.findById(id)
                    .map(process -> process.getWorkflowDefinitionId() + " (" + process.getBusinessKey() + ")").orElse(id);
            threadNames.put(thread, name);
            var dap = this.dap;
            if (dap != null) {
                dap.event("thread", object().put("reason", "started").put("threadId", thread));
            }
            return thread;
        });
    }

    private String threadName(String processId, int id) {
        var known = threadNames.get(id);
        if (known != null && !known.equals(processId)) {
            return known;
        }
        var name = processes == null ? null : processes.findById(processId)
                .map(process -> process.getWorkflowDefinitionId() + " (" + process.getBusinessKey() + ")").orElse(null);
        if (name != null) {
            threadNames.put(id, name);
        }
        return name != null ? name : "process " + id;
    }

    private String definitionOf(StepExecution execution) {
        if (execution.getWorkflowDefinitionId() != null) {
            return execution.getWorkflowDefinitionId();
        }
        return processes == null ? null : processes.findById(execution.getProcessId())
                .map(io.mateu.workflow.domain.aggregates.Process::getWorkflowDefinitionId).orElse(null);
    }

    private String parentOf(String processId) {
        return processes.findById(processId)
                .map(io.mateu.workflow.domain.aggregates.Process::getParentStepExecutionId)
                .flatMap(executions::findById)
                .map(StepExecution::getProcessId)
                .orElse(null);
    }

    private String label(StepExecution execution) {
        return steps == null ? "'" + execution.getStepId() + "'" : steps.label(execution);
    }

    private ObjectNode stackTrace(int threadId) {
        var stop = stopped;
        var processId = threads.entrySet().stream().filter(entry -> entry.getValue() == threadId)
                .map(Map.Entry::getKey).findFirst().orElse(stop.processId());
        var all = executions.findByProcessId(processId).stream()
                .filter(StepExecution::isRunOfItsStep)
                .sorted(Comparator.comparingLong(StepExecution::getOrder).reversed())
                .toList();
        var top = processId.equals(stop.processId()) ? executions.findById(stop.executionId()).orElse(null)
                : all.stream().filter(execution -> ABOUT_TO_RUN.contains(execution.getStatus())).findFirst().orElse(null);
        var list = new ArrayList<StepExecution>();
        if (top != null) {
            list.add(top);
        }
        all.stream().filter(execution -> execution.getStatus() == StepExecutionStatus.COMPLETED)
                .filter(execution -> top == null || !execution.getId().equals(top.getId()))
                .limit(50).forEach(list::add);
        var stackFrames = Json.JSON.createArrayNode();
        for (var execution : list) {
            var id = references.incrementAndGet();
            frames.put(id, new Frame(processId, execution.getId()));
            var definitionId = definitionOf(execution);
            var frame = stackFrames.addObject().put("id", id).put("name", label(execution)).put("column", 1);
            var lines = definitionId == null ? null : linesByDefinition.get(definitionId);
            frame.put("line", lines == null ? 0 : lines.lineOf(execution.getStepId()));
            if (lines != null) {
                frame.putObject("source").put("name", lines.file().getFileName().toString())
                        .put("path", lines.file().toString());
            }
        }
        return object().put("totalFrames", stackFrames.size()).set("stackFrames", stackFrames);
    }

    private ObjectNode scopes(int frameId) {
        var frame = frames.get(frameId);
        var scopes = Json.JSON.createArrayNode();
        if (frame == null) {
            return object().set("scopes", scopes);
        }
        var variables = container(() -> {
            var list = Json.JSON.createArrayNode();
            processes.findById(frame.processId()).ifPresent(process -> process.getVariables().stream()
                    .sorted(Comparator.comparing(Variable::name))
                    .forEach(variable -> add(list, variable.name(), Json.typedText(variable.value()))));
            return list;
        });
        processVariableScopes.put(variables, frame.processId());
        scopes.addObject().put("name", "Variables").put("variablesReference", variables).put("expensive", false);
        var execution = executions.findById(frame.executionId()).orElse(null);
        if (execution != null) {
            scopes.addObject().put("name", "Step").put("expensive", false).put("variablesReference", container(() -> {
                var list = Json.JSON.createArrayNode();
                add(list, "id", execution.getStepId());
                steps.find(execution.getProcessId(), execution.getWorkflowDefinitionId(), execution.getStepId())
                        .ifPresent(step -> {
                            add(list, "name", step.name());
                            add(list, "type", String.valueOf(step.type()));
                        });
                add(list, "status", execution.getStatus().name());
                add(list, "attempt", execution.getAttemptCount() + 1);
                if (execution.getItemIndex() != null) {
                    add(list, "index", execution.getItemIndex());
                    add(list, "item", execution.getItemLabel());
                }
                if (execution.getStepJson() != null) {
                    add(list, "definition", Json.typedText(execution.getStepJson()));
                }
                return list;
            }));
            var sent = runtime.invocations().stream()
                    .filter(invocation -> frame.processId().equals(invocation.processId())
                            && execution.getStepId().equals(invocation.stepId()))
                    .reduce((first, second) -> second);
            sent.ifPresent(invocation -> scopes.addObject().put("name", "Sent").put("expensive", false)
                    .put("variablesReference", container(() -> {
                        var list = Json.JSON.createArrayNode();
                        invocation.variables().forEach((name, value) -> add(list, name, Json.typedText(value)));
                        return list;
                    })));
            if (execution.getOutputJson() != null && !execution.getOutputJson().isBlank()) {
                scopes.addObject().put("name", "Output").put("expensive", false).put("variablesReference",
                        container(() -> children(Json.typedText(execution.getOutputJson()))));
            }
        }
        return object().set("scopes", scopes);
    }

    private int container(Supplier<ArrayNode> supplier) {
        var id = references.incrementAndGet();
        containers.put(id, supplier);
        return id;
    }

    private record Shown(String text, int reference) {
    }

    private Shown shown(Object value) {
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            var reference = container(() -> children(value));
            return new Shown(Json.brief(Json.write(value), 120), reference);
        }
        return new Shown(value == null ? "null" : value instanceof String text ? text : Json.write(value), 0);
    }

    private void add(ArrayNode list, String name, Object value) {
        var shown = shown(value);
        list.addObject().put("name", name).put("value", shown.text()).put("variablesReference", shown.reference());
    }

    private ArrayNode children(Object value) {
        var list = Json.JSON.createArrayNode();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, child) -> add(list, String.valueOf(key), child));
        } else if (value instanceof List<?> items) {
            for (var i = 0; i < items.size(); i++) {
                add(list, "[" + i + "]", items.get(i));
            }
        } else {
            add(list, "value", value);
        }
        return list;
    }

    private static String text(JsonNode node, String field) {
        var value = node.path(field).asText(null);
        return value == null || value.isBlank() ? null : value;
    }

    private static Path normalize(Path file) {
        return file.toAbsolutePath().normalize();
    }

    private static ObjectNode object() {
        return Json.JSON.createObjectNode();
    }
}
