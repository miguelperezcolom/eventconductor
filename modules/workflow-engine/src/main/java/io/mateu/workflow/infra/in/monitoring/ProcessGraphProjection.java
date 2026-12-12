package io.mateu.workflow.infra.in.monitoring;

import io.mateu.workflow.domain.aggregates.*;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.dtos.MessageType;
import java.time.LocalDateTime;
import java.util.*;
import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/** Frozen topology and masked execution overlays shared by the REST API and the console. */
public final class ProcessGraphProjection {
    private ProcessGraphProjection() {}
    public record Graph(WorkflowDefinition definition, Map<String, Object> overlay) {}

    public static Graph project(WorkflowDefinition definition, Process process,
                                List<StepExecution> steps, List<LogMessage> logs) {
        return project(definition, process, steps, logs, Map.of());
    }

    /**
     * {@link #project(WorkflowDefinition, Process, List, List)}, with the child runs this process's
     * PROCESS steps started ({@code parentStepExecutionId → child process id}, see {@link
     * #childProcessIds}), so a PROCESS node — or, for a forEach over PROCESS, each of its iterations —
     * carries the {@code childProcessId} the graph opens on a double click.
     */
    public static Graph project(WorkflowDefinition definition, Process process,
                                List<StepExecution> steps, List<LogMessage> logs,
                                Map<String, String> childProcessIds) {
        return project(definition, process, steps, logs, childProcessIds, Map.of());
    }

    /**
     * {@link #project(WorkflowDefinition, Process, List, List, Map)}, with how the steps of an inline
     * PROCESS body stand in each child run ({@code childProcessId → bodyStepId → state}, see {@link
     * #childBodyStates}): a forEach iteration or a plain inline PROCESS node carries it as {@code
     * body}, which the graph draws as that run's lane when the node is expanded.
     */
    public static Graph project(WorkflowDefinition definition, Process process,
                                List<StepExecution> steps, List<LogMessage> logs,
                                Map<String, String> childProcessIds,
                                Map<String, Map<String, String>> bodyStates) {
        var children = childProcessIds == null ? Map.<String, String>of() : childProcessIds;
        var bodies = bodyStates == null ? Map.<String, Map<String, String>>of() : bodyStates;
        var byStep = new HashMap<String, StepExecution>();
        for (var se : io.mateu.workflow.domain.services.StepExecutions.current(steps)) {
            byStep.merge(se.getStepId(), se, (a, b) -> {
                int ra = statusRank(a.getStatus()), rb = statusRank(b.getStatus());
                return rb != ra ? (rb > ra ? b : a) : (b.getAttemptCount() >= a.getAttemptCount() ? b : a);
            });
        }
        // A loop section's later pass that the run cancelled — the CHOICE took another way out — is the
        // step's current execution, and drawn as it stood the node read as cancelled, the grey of a
        // step that never ran, when it had run (and completed) on an earlier pass. The node stands for
        // the pass that ran; the cancelled one is noted on it.
        var cancelledPass = new HashMap<String, StepExecution>();
        for (var entry : new ArrayList<>(byStep.entrySet())) {
            if (entry.getValue().getStatus() != StepExecutionStatus.CANCELLED) continue;
            var ran = lastCompletedEarlierPass(entry.getValue(), steps);
            if (ran != null) {
                cancelledPass.put(entry.getKey(), entry.getValue());
                byStep.put(entry.getKey(), ran);
            }
        }
        var errors = latestErrorByStepExecution(logs);
        var order = executionOrder(byStep.values());
        var overlay = new HashMap<String, Object>();
        var sensitive = io.mateu.workflow.application.services.SensitiveVariableMasking.namesOf(process);
        byStep.forEach((id, execution) -> {
            var entry = overlayEntry(execution, errors.get(execution.id()), sensitive);
            if (order.containsKey(id)) entry.put("order", order.get(id));
            var cancelled = cancelledPass.get(id);
            if (cancelled != null) {
                entry.put("cancelledPass", cancelled.getIteration() + 1);
                entry.put("reason", "Completed on run " + (execution.getIteration() + 1)
                        + "; run " + (cancelled.getIteration() + 1) + " was cancelled");
            }
            putRunsAndIterations(entry, execution, steps, children, errors, bodies);
            var child = execution.id() == null ? null : children.get(execution.id());
            if (child != null && !execution.isContainer()) {
                entry.put("childProcessId", child);
                var body = bodies.get(child);
                if (body != null) entry.put("body", body);
            }
            overlay.put(id, entry);
        });
        putBoundaries(overlay, byStep, steps);
        return new Graph(withInjectedSteps(definition, steps), overlay);
    }

    /**
     * Scopes: the steps that wait for a scope's timer, message and event boundaries are not nodes of the
     * graph — they are folded into their scope's entry as {@code boundaries: {boundaryId: {state, fired}}},
     * the state being {@code idle} (the scope has not started), {@code armed}, {@code fired},
     * {@code interrupted} (fired and cut the scope short), {@code caught} (an error boundary that caught
     * the scope's failure), {@code void} (went off after the scope finished) or {@code cancelled}; and
     * {@code fired} how many times it went off while the scope ran (a repeating timer, more than once).
     */
    @SuppressWarnings("unchecked")
    static void putBoundaries(Map<String, Object> overlay, Map<String, StepExecution> byStep, List<StepExecution> all) {
        for (var entry : byStep.entrySet()) {
            var step = safeStep(entry.getValue().getStepJson());
            if (step == null || !step.isBoundaryWatcher()) continue;
            overlay.remove(entry.getKey());
            var scopeEntry = overlay.get(step.watches().scope());
            if (!(scopeEntry instanceof Map<?, ?>)) continue;
            var boundaries = (Map<String, Object>) ((Map<String, Object>) scopeEntry)
                    .computeIfAbsent("boundaries", k -> new java.util.LinkedHashMap<String, Object>());
            var watcher = entry.getValue();
            long fired = all.stream().filter(e -> entry.getKey().equals(e.getStepId())
                    && StepExecution.BOUNDARY_FIRED.equals(e.getBoundaryOutcome())).count();
            String state = switch (watcher.getStatus()) {
                case CREATED -> fired > 0 ? "armed" : "idle";
                case COMPLETED -> StepExecution.BOUNDARY_VOID.equals(watcher.getBoundaryOutcome()) ? "void" : "fired";
                case CANCELLED -> fired > 0 ? "fired" : "cancelled";
                default -> watcher.getStatus().isTerminal() ? "cancelled" : "armed";
            };
            var view = new java.util.LinkedHashMap<String, Object>();
            view.put("state", state);
            if (fired > 0) view.put("fired", fired);
            if (watcher.getDeadlineAt() != null && "armed".equals(state)) view.put("deadlineAt", watcher.getDeadlineAt().toString());
            boundaries.put(step.watches().boundary(), view);
        }
        for (var entry : byStep.entrySet()) {
            var outcome = entry.getValue().getBoundaryOutcome();
            if (outcome == null || !(overlay.get(entry.getKey()) instanceof Map<?, ?> scopeEntry)) continue;
            String boundaryId = null, state = null;
            if (outcome.startsWith(StepExecution.BOUNDARY_INTERRUPTED)) {
                boundaryId = outcome.substring(StepExecution.BOUNDARY_INTERRUPTED.length());
                state = "interrupted";
            } else if (outcome.startsWith("caught:")) {
                boundaryId = outcome.substring("caught:".length());
                state = "caught";
            }
            if (boundaryId == null) continue;
            var boundaries = (Map<String, Object>) ((Map<String, Object>) scopeEntry)
                    .computeIfAbsent("boundaries", k -> new java.util.LinkedHashMap<String, Object>());
            var view = boundaries.get(boundaryId) instanceof Map<?, ?> existing
                    ? (Map<String, Object>) existing : new java.util.LinkedHashMap<String, Object>();
            view.put("state", state);
            boundaries.put(boundaryId, view);
            ((Map<String, Object>) scopeEntry).put("reason", ("interrupted".equals(state)
                    ? "Interrupted by boundary '" : "Failure caught by boundary '") + boundaryId + "'");
        }
    }

    /**
     * The latest earlier pass of {@code current}'s step that completed — a superseded top-level
     * execution of the same step, not one a restart discarded — or null when none did.
     */
    static StepExecution lastCompletedEarlierPass(StepExecution current, List<StepExecution> all) {
        StepExecution best = null;
        for (var e : all) {
            if (e == current || e.getParentExecutionId() != null || !e.isSuperseded()) continue;
            if (!Objects.equals(current.getStepId(), e.getStepId())) continue;
            if (e.getStatus() != StepExecutionStatus.COMPLETED) continue;
            if (StepExecution.LOOP_DISCARDED.equals(e.getLoopDecision())) continue;
            if (e.getIteration() >= current.getIteration()) continue;
            if (best == null || e.getIteration() > best.getIteration()) best = e;
        }
        return best;
    }

    public static io.mateu.workflow.domain.aggregates.WorkflowDefinition safeDefinition(String definitionJson) {
        try {
            return definitionJson == null || definitionJson.isBlank() ? null
                    : pojoFromJson(definitionJson, io.mateu.workflow.domain.aggregates.WorkflowDefinition.class);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The definition augmented with the steps a DYNAMIC step injected into this process at runtime.
     *
     * <p>Injected steps are not in the definition — each lives only as a step execution carrying its
     * own frozen {@code stepJson} and marked with {@code injectedByStepExecutionId}. This appends
     * those (deserialised back to {@link io.mateu.workflow.domain.aggregates.Step}s) after the
     * declared steps, so the graph value is the process's real topology. When nothing was injected
     * the definition is returned untouched, so the common case pays nothing and behaves exactly as
     * before.
     */
    public static io.mateu.workflow.domain.aggregates.WorkflowDefinition withInjectedSteps(
            io.mateu.workflow.domain.aggregates.WorkflowDefinition def, List<StepExecution> stepExecutions) {
        var declaredIds = def.steps().stream()
                .map(io.mateu.workflow.domain.aggregates.Step::id)
                .collect(java.util.stream.Collectors.toSet());
        // One entry per injected step id (retries share it), in execution order, skipping any id the
        // definition already carries so an injected step never doubles a declared one.
        var injectedById = new java.util.LinkedHashMap<String, io.mateu.workflow.domain.aggregates.Step>();
        for (var se : stepExecutions) {
            if (se.getInjectedByStepExecutionId() == null) continue;
            var step = safeStep(se.getStepJson());
            if (step == null || step.id() == null) continue;
            if (declaredIds.contains(step.id()) || injectedById.containsKey(step.id())) continue;
            injectedById.put(step.id(), step);
        }
        if (injectedById.isEmpty()) return def;
        var allSteps = new ArrayList<>(def.steps());
        allSteps.addAll(injectedById.values());
        return def.withSteps(allSteps);
    }

    /**
     * How a step's row reads in the Steps tab: its id, and for a loop's later pass or a forEach
     * iteration which one it is — "reserve · Hab. 101" (its forEach label) or "reserve · item 2", "poll · run 3".
     */
    public static String rowName(StepExecution se) {
        if (se.isIteration()) {
            // Read through the getters (not StepExecution#iterationName) so a mocked execution reads the same.
            return se.getStepId() + " · " + (se.getItemLabel() != null && !se.getItemLabel().isBlank() ? se.getItemLabel()
                    : "item " + (se.getItemIndex() == null ? "?" : se.getItemIndex()))
                    + (se.getIteration() > 0 ? " (run " + (se.getIteration() + 1) + ")" : "");
        }
        if (se.getIteration() > 0) {
            return se.getStepId() + " · run " + (se.getIteration() + 1);
        }
        return se.getStepId();
    }

    /**
     * Adds to a node's overlay how many times its step ran ({@code runs}, for a loop) and how its
     * forEach's iterations stand ({@code iterations}: total, completed, failed, active).
     */
    public static void putRunsAndIterations(Map<String, Object> entry, StepExecution current, List<StepExecution> all) {
        putRunsAndIterations(entry, current, all, Map.of(), Map.of());
    }

    /** How many iterations the graph is sent one by one; the summary still counts them all. */
    public static final int MAX_LISTED_ITERATIONS = 100;

    /**
     * {@link #putRunsAndIterations(Map, StepExecution, List)}, and a forEach's iterations one by one
     * ({@code iterations.items}: index, state, reason, error, attempt and — for a forEach over PROCESS
     * — the {@code childProcessId} each started), in item order and at most {@link
     * #MAX_LISTED_ITERATIONS} of them, which is what the graph draws when the node is expanded.
     */
    public static void putRunsAndIterations(Map<String, Object> entry, StepExecution current, List<StepExecution> all,
                                            Map<String, String> childProcessIds, Map<String, String> errors) {
        putRunsAndIterations(entry, current, all, childProcessIds, errors, Map.of());
    }

    /**
     * {@link #putRunsAndIterations(Map, StepExecution, List, Map, Map)}, each listed iteration also
     * carrying its forEach {@code itemLabel} and — for a forEach over an inline PROCESS body — the
     * {@code body} states of the child run it started.
     */
    public static void putRunsAndIterations(Map<String, Object> entry, StepExecution current, List<StepExecution> all,
                                            Map<String, String> childProcessIds, Map<String, String> errors,
                                            Map<String, Map<String, String>> bodyStates) {
        long runs = all.stream()
                .filter(e -> e.getParentExecutionId() == null && current.getStepId().equals(e.getStepId())
                        && !io.mateu.workflow.domain.aggregates.StepExecution.LOOP_DISCARDED.equals(e.getLoopDecision())
                        && (e.getStartedAt() != null || e.getStatus() == StepExecutionStatus.COMPLETED))
                .count();
        if (runs > 1) {
            entry.put("runs", runs);
        }
        if (current.isContainer() && current.totalIterations() >= 0) {
            var iterations = io.mateu.workflow.domain.services.StepExecutions.iterationsOf(current, all);
            var summary = new HashMap<String, Object>();
            summary.put("total", current.totalIterations());
            summary.put("completed", iterations.stream().filter(i -> i.getStatus() == StepExecutionStatus.COMPLETED).count());
            summary.put("failed", iterations.stream().filter(i -> i.getStatus() == StepExecutionStatus.ERROR
                    || i.getStatus() == StepExecutionStatus.TIMEOUT).count());
            summary.put("active", iterations.stream().filter(i -> i.getStatus().keepsTheProcessInFlight()).count());
            var items = iterationItems(iterations, childProcessIds, errors, bodyStates);
            if (!items.isEmpty()) {
                summary.put("items", items);
            }
            entry.put("iterations", summary);
        }
    }

    /**
     * One entry per item: when an item has several live executions (a retry that did not supersede
     * the earlier attempt), the most telling one — the same rule the step-level overlay applies.
     */
    static List<Map<String, Object>> iterationItems(List<StepExecution> iterations,
                                                     Map<String, String> childProcessIds, Map<String, String> errors) {
        return iterationItems(iterations, childProcessIds, errors, Map.of());
    }

    static List<Map<String, Object>> iterationItems(List<StepExecution> iterations,
                                                     Map<String, String> childProcessIds, Map<String, String> errors,
                                                     Map<String, Map<String, String>> bodyStates) {
        var byIndex = new TreeMap<Integer, StepExecution>();
        for (var it : iterations) {
            if (it.getItemIndex() == null) continue;
            byIndex.merge(it.getItemIndex(), it, (a, b) -> {
                int ra = statusRank(a.getStatus()), rb = statusRank(b.getStatus());
                return rb != ra ? (rb > ra ? b : a) : (b.getAttemptCount() >= a.getAttemptCount() ? b : a);
            });
        }
        // Copied into maps that tolerate a null key: an execution not yet stored has no id.
        var children = childProcessIds == null ? new HashMap<String, String>() : new HashMap<>(childProcessIds);
        var errorById = errors == null ? new HashMap<String, String>() : new HashMap<>(errors);
        var items = new ArrayList<Map<String, Object>>();
        for (var it : byIndex.values()) {
            if (items.size() >= MAX_LISTED_ITERATIONS) break;
            var item = new LinkedHashMap<String, Object>();
            item.put("index", it.getItemIndex());
            if (it.getItemLabel() != null && !it.getItemLabel().isBlank()) item.put("itemLabel", it.getItemLabel());
            if (it.getStatus() != StepExecutionStatus.CREATED || it.getAttemptCount() > 0) {
                item.put("state", overlayState(it.getStatus()));
            }
            var error = errorById.get(it.id());
            item.put("reason", reasonFor(it, null, error));
            if (error != null) item.put("error", error);
            if (it.getAttemptCount() > 0) item.put("attempt", it.getAttemptCount());
            var child = children.get(it.id());
            if (child != null) {
                item.put("childProcessId", child);
                var body = bodyStates == null ? null : bodyStates.get(child);
                if (body != null) item.put("body", body);
            }
            items.add(item);
        }
        return items;
    }

    /**
     * The runs this process's PROCESS steps started, as {@code parentStepExecutionId → child process
     * id}. Asks the store only when the definition has a PROCESS step that has executions, and then
     * once, for all of them — never once per step or per iteration.
     */
    public static Map<String, String> childProcessIds(WorkflowDefinition definition, List<StepExecution> steps,
                                                      io.mateu.workflow.application.out.ProcessRepository processes) {
        if (definition == null || processes == null || steps == null) return Map.of();
        // The topology the process really has: a DYNAMIC step may have injected the PROCESS step.
        var processStepIds = withInjectedSteps(definition, steps).steps().stream()
                .filter(step -> step.type() == StepType.PROCESS)
                .map(io.mateu.workflow.domain.aggregates.Step::id)
                .collect(java.util.stream.Collectors.toSet());
        if (processStepIds.isEmpty()) return Map.of();
        var executionIds = steps.stream()
                .filter(se -> processStepIds.contains(se.getStepId()))
                .map(StepExecution::id)
                .toList();
        if (executionIds.isEmpty()) return Map.of();
        return processes.findChildIdsByParentStepExecutionIds(executionIds);
    }

    /**
     * How many lanes the graph draws for an expanded forEach over an inline PROCESS body — the same
     * cap as its iteration cards — and so how many child runs {@link #childBodyStates} reads the
     * steps of, per such step. The lanes past it are summarised; the Steps tab lists them all.
     */
    public static final int MAX_BODY_LANES = 20;

    /**
     * How the body steps of this process's inline PROCESS steps stand in the child runs they started:
     * {@code childProcessId → bodyStepId → overlay state}. Only inline bodies (a named child workflow
     * is opened, not drawn in line), only the first {@link #MAX_BODY_LANES} items of a forEach, and
     * one store call for all of those children together — never one per child.
     *
     * @param childProcessIds what {@link #childProcessIds} found ({@code parentStepExecutionId →
     *                        child process id})
     */
    public static Map<String, Map<String, String>> childBodyStates(
            WorkflowDefinition definition, List<StepExecution> steps, Map<String, String> childProcessIds,
            io.mateu.workflow.application.out.StepExecutionRepository stepExecutions) {
        if (definition == null || steps == null || childProcessIds == null || childProcessIds.isEmpty()
                || stepExecutions == null) return Map.of();
        var inlineStepIds = withInjectedSteps(definition, steps).steps().stream()
                .filter(io.mateu.workflow.domain.services.EmbeddedProcessDefinitions::isInlineProcess)
                .map(io.mateu.workflow.domain.aggregates.Step::id)
                .collect(java.util.stream.Collectors.toSet());
        if (inlineStepIds.isEmpty()) return Map.of();
        var wanted = new LinkedHashSet<String>();
        // Iterations by container, so each forEach contributes its first MAX_BODY_LANES items only.
        var itemsByContainer = new HashMap<String, TreeMap<Integer, List<StepExecution>>>();
        for (var se : steps) {
            if (se.id() == null || !inlineStepIds.contains(se.getStepId())) continue;
            if (se.isIteration()) {
                if (se.getItemIndex() == null || se.getParentExecutionId() == null) continue;
                itemsByContainer.computeIfAbsent(se.getParentExecutionId(), k -> new TreeMap<>())
                        .computeIfAbsent(se.getItemIndex(), k -> new ArrayList<>()).add(se);
            } else if (!se.isContainer() && io.mateu.workflow.domain.services.StepExecutions.isCurrent(se)) {
                var child = childProcessIds.get(se.id());
                if (child != null) wanted.add(child);
            }
        }
        for (var byIndex : itemsByContainer.values()) {
            int lanes = 0;
            for (var executions : byIndex.values()) {
                if (lanes++ >= MAX_BODY_LANES) break;
                for (var se : executions) {
                    var child = childProcessIds.get(se.id());
                    if (child != null) wanted.add(child);
                }
            }
        }
        if (wanted.isEmpty()) return Map.of();
        var result = new LinkedHashMap<String, Map<String, String>>();
        stepExecutions.findByProcessIds(wanted).forEach((childId, executions) -> {
            var byStep = new LinkedHashMap<String, StepExecution>();
            for (var se : io.mateu.workflow.domain.services.StepExecutions.current(executions)) {
                if (se.isIteration()) continue;   // a forEach inside the body reads as its container
                byStep.merge(se.getStepId(), se, (a, b) -> {
                    int ra = statusRank(a.getStatus()), rb = statusRank(b.getStatus());
                    return rb != ra ? (rb > ra ? b : a) : (b.getAttemptCount() >= a.getAttemptCount() ? b : a);
                });
            }
            var states = new LinkedHashMap<String, String>();
            byStep.forEach((stepId, se) -> {
                if (se.getStatus() != StepExecutionStatus.CREATED || se.getAttemptCount() > 0) {
                    states.put(stepId, overlayState(se.getStatus()));
                }
            });
            result.put(childId, states);
        });
        return result;
    }

    /** Overlay state token understood by the graph component. */
    public static String overlayState(StepExecutionStatus status) {
        return switch (status) {
            case REVIEW_REQUIRED -> "REVIEW_REQUIRED";
            case RUNNING -> "RUNNING";
            case COMPLETED -> "COMPLETED";
            case ERROR -> "ERROR";
            // TIMEOUT gets its own token (not folded into ERROR): the graph draws it with its own
            // amber clock badge, since a step that ran out of time is not the same as one that failed.
            case TIMEOUT -> "TIMEOUT";
            case CANCELLED -> "CANCELLED";
            // A step parked in a lock queue gets its own token so the graph can badge it distinctly
            // (a padlock, not a plain spinner) — it is waiting for a lock, not for a worker.
            case WAITING_ON_LOCK -> "WAITING_ON_LOCK";
            // A step waiting out its retry backoff reads as pending work on the graph, not as an
            // error — it failed but is going to run again, and the overlay reason spells that out.
            case CREATED, PENDING, AWAITING_RETRY -> "PENDING";
        };
    }

    /** How "telling" a status is when several executions exist for one step (retries). */
    public static int statusRank(StepExecutionStatus status) {
        return switch (status) {
            case REVIEW_REQUIRED -> 6;
            case ERROR, TIMEOUT -> 5;
            case RUNNING -> 4;
            // A pending retry outranks a plain pending: it is the more telling of the two when a
            // step has several executions, because it says the last attempt failed.
            case AWAITING_RETRY -> 4;
            case PENDING -> 3;
            // Parked on a lock: waiting work, as telling as a plain pending.
            case WAITING_ON_LOCK -> 3;
            case CREATED -> 2;
            case COMPLETED -> 1;
            case CANCELLED -> 0;
        };
    }

    /**
     * The overlay entry the graph hover reads: the step's state plus the consolidated "why it is
     * here" and the detail an operator needs to answer it without opening the code — the parked
     * reason, the last error, retry count, what it awaits, deadlines and its variable snapshot.
     */
    public static Map<String, Object> overlayEntry(StepExecution se, String error) {
        return overlayEntry(se, error, io.mateu.workflow.crypto.SensitiveNames.NONE);
    }

    /** {@link #overlayEntry(StepExecution, String)}, the step's sensitive variables masked. */
    public static Map<String, Object> overlayEntry(StepExecution se, String error, io.mateu.workflow.crypto.SensitiveNames sensitive) {
        var step = safeStep(se.getStepJson());
        var status = se.getStatus();
        var entry = new HashMap<String, Object>();
        // A step the run has not reached — CREATED, never attempted — has no state on the graph:
        // drawn as pending it took the marching "waiting" border, and every step downstream of the
        // current one looked as if the process were waiting on it. Only work that is really waiting
        // (started, or queued for a retry) marches; the rest is dimmed as not visited yet.
        if (status != StepExecutionStatus.CREATED || se.getAttemptCount() > 0) {
            entry.put("state", overlayState(status));
        }
        entry.put("reason", reasonFor(se, step, error));
        // A step a DYNAMIC step added at runtime, not one the definition declared. The graph badges
        // these so an operator can tell what the running process grew from what its author wrote;
        // the injector id is carried too, for tooling that wants to trace it back.
        if (se.getInjectedByStepExecutionId() != null) {
            entry.put("injected", true);
            entry.put("injectedBy", se.getInjectedByStepExecutionId());
        }
        if (status == StepExecutionStatus.RUNNING) entry.put("active", true);
        if (error != null) entry.put("error", error);
        if (se.getAttemptCount() > 0) entry.put("attempt", se.getAttemptCount());
        if (step != null && step.retries() > 0) entry.put("maxRetries", step.retries());
        if (se.getAwaitingMessageName() != null) entry.put("awaitingMessage", se.getAwaitingMessageName());
        if (se.getAwaitingCorrelationKey() != null) entry.put("correlationKey", se.getAwaitingCorrelationKey());
        if (se.getDeadlineAt() != null) entry.put("deadlineAt", se.getDeadlineAt().toString());
        if (se.getStartedAt() != null) entry.put("startedAt", se.getStartedAt().toString());
        if (se.getWorkerId() != null) entry.put("worker", se.getWorkerId());
        if (se.getFailureCode() != null) entry.put("failureCode", se.getFailureCode());
        if (se.getBoundaryOutcome() != null) entry.put("boundaryOutcome", se.getBoundaryOutcome());
        var userTask = step != null && step.type() == StepType.USER_TASK;
        if (userTask) {
            // What the card says instead of the task's plumbing: the form it shows and who it is for.
            if (step.formId() != null && !step.formId().isBlank()) entry.put("form", step.formId());
            var assignment = se.assignment();
            if (assignment != null) {
                if (assignment.assignee() != null) entry.put("assignee", assignment.assignee());
                var offered = new ArrayList<String>();
                assignment.candidateUsers().forEach(offered::add);
                assignment.candidateGroups().forEach(g -> offered.add("group " + g));
                if (!offered.isEmpty()) entry.put("candidates", String.join(", ", offered));
            }
        }
        var vars = se.getVariables();
        if (vars != null && !vars.isEmpty()) {
            entry.put("variables", vars.stream()
                    .filter(v -> !isEngineInternal(v.name(), userTask))
                    .limit(12)
                    .map(v -> Map.of("name", v.name() == null ? "" : v.name(),
                            "value", v.value() == null ? "" : io.mateu.workflow.application.services.SensitiveVariableMasking.shown(v.name(), v.value(), sensitive)))
                    .toList());
        }
        return entry;
    }

    /**
     * A variable the engine put on the step for its own use, not one of the process's: the
     * {@code __}-prefixed request/assignment/escalation snapshots ({@code __task}, {@code __http},
     * {@code __escalations}…), and a USER_TASK's {@code formId}, which the card shows as its form.
     */
    static boolean isEngineInternal(String name, boolean userTask) {
        if (name == null || name.isBlank()) return true;
        return io.mateu.workflow.dtos.humantasks.HumanTaskAssignment.isInternalVariable(name) || (userTask && "formId".equals(name));
    }

    /**
     * What ran first, second, third — by step id, for the numbers the diagram puts on its nodes.
     *
     * <p>The graph draws the shape of a workflow, and the shape does not say what order a
     * particular process actually took: two branches drawn side by side ran in some order, a loop
     * drawn as one node ran several times, and a step that was skipped is drawn exactly where it
     * would have been. A tick answers "did this run"; the number answers "when", which is the
     * question an operator reading a finished process is usually asking.
     *
     * <p>Ordered by {@code startedAt}, since that is when a step took its turn — not by when it
     * finished, which would number a slow first step after the quick one that followed it. A step
     * that has no {@code startedAt} is ordered by {@code finishedAt} instead: not every step gets
     * one, since it is stamped where a task is dispatched to a worker and an END step is never
     * dispatched anywhere. Leaving those unnumbered was the first attempt and it was worse than no
     * numbers at all — the browser test caught an END wearing a tick and no number, which reads as
     * a step that never ran.
     *
     * <p>Steps with neither timestamp are left out and get no number, which is the honest reading:
     * an unnumbered node is one that has not had its turn.
     *
     * <p>Ties are broken by step id so that two steps starting in the same instant — which
     * parallel branches routinely do — are numbered the same way on every poll. An arbitrary but
     * stable order beats a number that changes under the reader every two seconds.
     */
    public static Map<String, Integer> executionOrder(Collection<StepExecution> executions) {
        var started = executions.stream()
                .filter(se -> whenItRan(se) != null)
                .sorted(Comparator.comparing(ProcessGraphProjection::whenItRan)
                        .thenComparing(StepExecution::getStepId))
                .toList();
        var order = new HashMap<String, Integer>();
        for (var i = 0; i < started.size(); i++) {
            order.put(started.get(i).getStepId(), i + 1);
        }
        return order;
    }

    /** When a step took its turn: when it started, or — for the steps nothing dispatches — when it
     * finished. Null for a step that has done neither. */
    public static LocalDateTime whenItRan(StepExecution se) {
        return se.getStartedAt() != null ? se.getStartedAt() : se.getFinishedAt();
    }

    /** Latest error message per step execution id, so a failed step can show its own cause. */
    public static Map<String, String> latestErrorByStepExecution(List<LogMessage> logs) {
        var latest = new HashMap<String, String>();
        var when = new HashMap<String, LocalDateTime>();
        for (var lm : logs) {
            if (!MessageType.isError(lm.getMessageType())) continue;
            var eid = lm.getStepExecutionId();
            if (eid == null) continue;
            var ts = lm.getTimestamp();
            if (!when.containsKey(eid) || (ts != null && ts.isAfter(when.get(eid)))) {
                when.put(eid, ts);
                latest.put(eid, lm.getMessage());
            }
        }
        return latest;
    }

    /** Human-legible answer to "why is this step here?", read straight from the DSL vocabulary. */
    public static String reasonFor(StepExecution se, io.mateu.workflow.domain.aggregates.Step step, String error) {
        var type = step != null ? step.type() : null;
        return switch (se.getStatus()) {
            case REVIEW_REQUIRED -> "Agent invocation requires reconciliation before the process can resume";
            case RUNNING -> "Running" + (se.getWorkerId() != null ? " on worker " + se.getWorkerId() : "");
            case CREATED -> se.getAttemptCount() > 0 ? "Queued for retry" : "Queued, not started yet";
            case PENDING -> pendingReason(se, type);
            case AWAITING_RETRY -> "Waiting to retry (attempt " + (se.getAttemptCount() + 1) + ")"
                    + (se.getDeadlineAt() != null ? " at " + se.getDeadlineAt() : "");
            case ERROR -> (se.getAttemptCount() > 0 ? "Failed on attempt " + (se.getAttemptCount() + 1) : "Failed")
                    + (error != null ? ": " + error : "");
            case TIMEOUT -> "Timed out" + (se.getDeadlineAt() != null ? " (deadline " + se.getDeadlineAt() + ")" : "");
            case COMPLETED -> "Completed";
            case CANCELLED -> "Cancelled";
            case WAITING_ON_LOCK -> "Waiting for a lock";
        };
    }

    public static String pendingReason(StepExecution se, StepType type) {
        if (se.getAwaitingMessageName() != null) {
            return "Waiting for message '" + se.getAwaitingMessageName() + "'"
                    + (se.getAwaitingCorrelationKey() != null ? " with key '" + se.getAwaitingCorrelationKey() + "'" : "");
        }
        if (type == StepType.TIMER && se.getDeadlineAt() != null) return "Waiting for timer until " + se.getDeadlineAt();
        if (type == StepType.USER_TASK) {
            var assignment = se.assignment();
            var next = se.nextEscalationAt();
            return "Waiting for a human task"
                    + (assignment != null && assignment.assignee() != null ? " (assigned to " + assignment.assignee() + ")" : "")
                    + (se.escalationsFired() > 0 ? ", escalated " + se.escalationsFired() + "x" : "")
                    + (next != null ? ", next escalation at " + next : "");
        }
        if (type == StepType.PROCESS) return "Waiting for a child process to finish";
        if (se.getDeadlineAt() != null) return "Waiting (times out at " + se.getDeadlineAt() + ")";
        return "Waiting for its preconditions";
    }

    /** Deserialize the frozen step definition an execution ran with; null if it cannot be read. */
    public static io.mateu.workflow.domain.aggregates.Step safeStep(String stepJson) {
        try {
            return stepJson == null ? null : pojoFromJson(stepJson, io.mateu.workflow.domain.aggregates.Step.class);
        } catch (Exception e) {
            return null;
        }
    }

}
