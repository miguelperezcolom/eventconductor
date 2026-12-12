package io.mateu.workflow.domain.services;

import io.mateu.workflow.domain.aggregates.Boundary;
import io.mateu.workflow.domain.aggregates.BoundaryWatch;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;
import static io.mateu.core.infra.JsonSerializer.toJson;

/**
 * Scopes and their boundaries: the rules the engine applies to a PROCESS step that declares
 * {@code boundary:} handlers (see {@link Boundary}), in one place so that the orchestrator, the process
 * status, the saga and the console all read a boundary the same way.
 *
 * <p><b>The scope is the PROCESS step's child process.</b> That is the group of steps a boundary acts on:
 * it already has a lifetime of its own, is cancelled or rolled back as a whole (down to grandchildren), has
 * its own saga, explicit inputs and outputs, and is versioned with its parent. A boundary adds what BPMN's
 * boundary events add to a sub-process — a way out of it other than its end.
 *
 * <p><b>Timer, message and event boundaries</b> are waited for by a step the engine adds to the process
 * beside each scope — a TIMER or a WAIT_FOR_MESSAGE ({@link #watchersOf}) — so they use the engine's own
 * timers, message correlation and event delivery, durable and distributed as those are. Such a watcher runs
 * while its scope does: it starts when the scope starts, is cancelled when the scope ends, and when it goes
 * off while the scope is still running it <em>fires</em> — cutting the scope short if the boundary is
 * interrupting — and the boundary's {@code goTo} step runs.
 *
 * <p><b>Error boundaries</b> need no watcher: a scope that ends ERROR (or TIMEOUT) with a code one of its
 * error boundaries catches is a handled failure, as a timeout routed to its {@code onTimeoutStepId} is —
 * the process does not fail, nothing is compensated above it, and the boundary's {@code goTo} runs.
 */
public final class ScopeBoundaries {

    /** Separates a scope's id from its boundary's in the id of the step that waits for it. */
    public static final String WATCHER_SEPARATOR = "~";

    /** The code a failure carries when its step timed out rather than reporting one. */
    public static final String TIMEOUT_CODE = "TIMEOUT";

    /** The code a PROCESS step fails with when its child rolled itself back on purpose (an END with compensate). */
    public static final String COMPENSATED_CODE = "COMPENSATED";

    /** The code a PROCESS step fails with when its child was cancelled. */
    public static final String CANCELLED_CODE = "CANCELLED";

    private static final Pattern CODE = Pattern.compile("^([A-Z][A-Z0-9_.-]*)(?::|$)");

    private ScopeBoundaries() {
    }

    // ------------------------------------------------------------------------------- failure codes

    /**
     * The business error code a failure reason carries: {@code CODE} or {@code CODE: message}, as a
     * TaskFailure, the HTTP worker or a named HTTP error reports it — upper case, digits, {@code _}, {@code .}
     * and {@code -}. Null when it carries none (an unexpected exception's {@code java.lang...: ...}).
     */
    public static String codeOf(String reason) {
        if (reason == null) {
            return null;
        }
        var text = reason.trim();
        if (io.mateu.workflow.worker.FailureMarkers.isNonRetryable(text)) {
            text = text.substring(io.mateu.workflow.worker.FailureMarkers.NON_RETRYABLE.length()).trim();
        }
        var matcher = CODE.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** The code an execution's failure carries: {@code TIMEOUT} for a timeout, its recorded code for an error. */
    public static String failureCodeOf(StepExecution execution) {
        if (execution == null) {
            return null;
        }
        if (execution.getStatus() == StepExecutionStatus.TIMEOUT) {
            return TIMEOUT_CODE;
        }
        return execution.getFailureCode();
    }

    // ------------------------------------------------------------------------------- error boundaries

    /** The first of the scope's error boundaries that catches this execution's failure, or null. */
    public static Boundary catching(Step step, StepExecution execution) {
        if (step == null || execution == null || !isFailure(execution.getStatus())) {
            return null;
        }
        var code = failureCodeOf(execution);
        for (var boundary : step.boundaries()) {
            if (boundary.kind() == Boundary.Kind.ERROR && boundary.catches(code)) {
                return boundary;
            }
        }
        return null;
    }

    /** The effective id of the error boundary that catches this execution's failure, or null. */
    public static String catchingId(Step step, StepExecution execution) {
        var boundary = catching(step, execution);
        return boundary == null ? null : boundary.effectiveId(step.boundaries().indexOf(boundary));
    }

    /**
     * Whether this failed execution is handled forward rather than failing its process: a TIMEOUT its step
     * routes to an {@code onTimeoutStepId}, or a failure one of its scope's error boundaries catches. False
     * for anything that did not fail.
     */
    public static boolean isHandledFailure(StepExecution execution) {
        if (execution == null || !isFailure(execution.getStatus()) || execution.getStepJson() == null) {
            return false;
        }
        Step step;
        try {
            step = pojoFromJson(execution.getStepJson(), Step.class);
        } catch (RuntimeException e) {
            return false;
        }
        return isHandledFailure(step, execution);
    }

    /** {@link #isHandledFailure(StepExecution)} with the step already parsed. */
    public static boolean isHandledFailure(Step step, StepExecution execution) {
        if (step == null || execution == null || !isFailure(execution.getStatus())) {
            return false;
        }
        if (execution.getStatus() == StepExecutionStatus.TIMEOUT
                && step.onTimeoutStepId() != null && !step.onTimeoutStepId().isBlank()) {
            return true;
        }
        return catching(step, execution) != null;
    }

    private static boolean isFailure(StepExecutionStatus status) {
        return status == StepExecutionStatus.ERROR || status == StepExecutionStatus.TIMEOUT;
    }

    // ------------------------------------------------------------------------------- watchers

    /** The id of the step that waits for a scope's boundary. */
    public static String watcherId(String scopeId, String boundaryId) {
        return scopeId + WATCHER_SEPARATOR + boundaryId;
    }

    /** The boundary of {@code scope} with this effective id, or null. */
    public static Boundary boundary(Step scope, String boundaryId) {
        if (scope == null || boundaryId == null) {
            return null;
        }
        var boundaries = scope.boundaries();
        for (int i = 0; i < boundaries.size(); i++) {
            if (boundaryId.equals(boundaries.get(i).effectiveId(i))) {
                return boundaries.get(i);
            }
        }
        return null;
    }

    /** These steps followed by the watchers of every timer, message and event boundary they declare. */
    public static List<Step> withWatchers(List<Step> steps) {
        if (steps == null) {
            return List.of();
        }
        var watchers = watchersOf(steps);
        if (watchers.isEmpty()) {
            return steps;
        }
        var all = new ArrayList<Step>(steps);
        all.addAll(watchers);
        return all;
    }

    /**
     * The steps the engine adds to a process for the timer, message and event boundaries of these steps: a
     * TIMER for a timer, a WAIT_FOR_MESSAGE for a message (fed by a domain event when the boundary has
     * {@code onEvent}). Each is marked with {@link BoundaryWatch} and has no preconditions — what starts it
     * is its scope starting.
     */
    public static List<Step> watchersOf(List<Step> steps) {
        var watchers = new ArrayList<Step>();
        if (steps == null) {
            return watchers;
        }
        for (var scope : steps) {
            if (scope == null || scope.type() != StepType.PROCESS) {
                continue;
            }
            var boundaries = scope.boundaries();
            for (int i = 0; i < boundaries.size(); i++) {
                var boundary = boundaries.get(i);
                var kind = boundary.kind();
                if (kind == null || kind == Boundary.Kind.ERROR) {
                    continue;
                }
                watchers.add(watcher(scope, boundary, i));
            }
        }
        return watchers;
    }

    private static Step watcher(Step scope, Boundary boundary, int index) {
        var boundaryId = boundary.effectiveId(index);
        var json = new LinkedHashMap<String, Object>();
        json.put("id", watcherId(scope.id(), boundaryId));
        json.put("workflowDefinitionId", scope.workflowDefinitionId());
        json.put("name", label(scope, boundary, boundaryId));
        if (boundary.kind() == Boundary.Kind.TIMER) {
            json.put("type", StepType.TIMER.name());
            if (boundary.timer() > 0) {
                json.put("duration", boundary.timer());
            }
            if (boundary.until() != null) {
                json.put("until", boundary.until());
            }
        } else {
            json.put("type", StepType.WAIT_FOR_MESSAGE.name());
            var message = boundary.message();
            var name = message == null || message.name() == null || message.name().isBlank()
                    ? watcherId(scope.id(), boundaryId) : message.name().trim();
            json.put("messageName", name);
            json.put("correlationExpression", message == null ? null : message.correlation());
            if (boundary.onEvent() != null) {
                json.put("onEvent", boundary.onEvent());
            }
        }
        json.put("watches", Map.of("scope", scope.id(), "boundary", boundaryId));
        return pojoFromJson(toJson(json), Step.class);
    }

    private static String label(Step scope, Boundary boundary, String boundaryId) {
        var scopeName = scope.name() == null || scope.name().isBlank() ? scope.id() : scope.name();
        var what = boundary.name() != null && !boundary.name().isBlank() ? boundary.name()
                : switch (boundary.kind()) {
                    case TIMER -> boundary.timer() > 0
                            ? "after " + java.time.Duration.ofMillis(boundary.timer()).toString().substring(2).toLowerCase()
                            : "at a moment";
                    case MESSAGE -> boundary.onEvent() != null ? "event " + boundary.onEvent().type()
                            : "message " + (boundary.message() == null ? boundaryId : boundary.message().name());
                    default -> boundaryId;
                };
        return scopeName + " · " + what;
    }

    /** The scope step a watcher waits for, or null when {@code step} is not a watcher. */
    public static String scopeOf(Step step) {
        return step == null || step.watches() == null ? null : step.watches().scope();
    }
}
