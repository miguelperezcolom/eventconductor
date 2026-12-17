package io.mateu.workflow.worker.api;

import io.mateu.workflow.dtos.MessageType;

/**
 * What a {@link TaskHandler} is told about the task it is running and the levers it has while it
 * runs. Created per task by the runtime; never implemented by application code.
 */
public interface TaskContext {

    /** The engine's step-execution id — the reply and any cancellation are keyed by it. */
    String taskExecutionId();

    String processId();

    String workflowDefinitionId();

    /** The workflow step this task is running for. */
    String stepId();

    /**
     * Whether the engine has asked to cancel this task. Polled by a long-running handler to bail
     * out early; the runtime also checks it before starting and before replying, so a handler that
     * ignores this is still cancelled at those points. Non-consuming — safe to call repeatedly.
     */
    boolean isCancelled();

    /**
     * Reports progress: sends a {@code RUNNING} status, which resets the step's timeout clock. Call
     * it from a long task so a slow-but-healthy run is not mistaken for a lost one. A non-blank
     * {@code message} is also sent as an Info line of the step's log (2.50), as {@link #log(String)}.
     */
    void progress(String message);

    /**
     * Writes a line in the step's log on the engine — the process's Messages (or, for
     * {@link MessageType#Error}, Errors) tab, beside the engine's own lines — while the task runs (2.50).
     * Best effort: a line the engine cannot take is logged by the worker and dropped, never failing the
     * task. Lines are cut to {@link io.mateu.workflow.input.TaskReportLimits#MAX_LOG_MESSAGE_LENGTH} and at
     * most {@link io.mateu.workflow.input.TaskReportLimits#MAX_LOG_LINES_PER_TASK} are sent per attempt.
     * Never pass a credential: a sensitive variable's value is masked by the engine, anything else is not.
     *
     * <p>An Error line is information, not an outcome: to fail the task, throw (or {@code TaskFailure}).
     */
    default void log(MessageType type, String message) {
    }

    /** {@link #log(MessageType, String)} at Info. */
    default void log(String message) {
        log(MessageType.Info, message);
    }

    /** {@link #log(MessageType, String)} at Warning. */
    default void warn(String message) {
        log(MessageType.Warning, message);
    }

    /** {@link #log(MessageType, String)} at Error — the task keeps running; throw to fail it. */
    default void error(String message) {
        log(MessageType.Error, message);
    }

    /**
     * Attaches a link to the process — shown in its Resources tab and by {@code GET .../processes/{id}/resources}
     * (2.50): a document the task produced, the ticket it opened, a dashboard. {@code url} must be an absolute
     * {@code http}/{@code https} URL; an invalid one is logged by the worker and dropped. At most
     * {@link io.mateu.workflow.input.TaskReportLimits#MAX_RESOURCES_PER_TASK} per attempt. Best effort, as
     * {@link #log}.
     */
    default void resource(String name, String url) {
    }

    /**
     * Merges variables into the process now, while the task still runs (2.50), so the Variables tab and the
     * API show them before it answers. Values are bound as the task's output is (a record, map or list becomes
     * its JSON text) and sealed like it when sensitive. The step's completion still reports its own outputs.
     *
     * <p>Not for a step that declares an {@code output} mapping (its contract is that only the mapping reaches
     * the process: the engine ignores the update and logs a warning), nor visible on the process for a forEach
     * iteration (kept on the iteration, as its outputs are). Best effort, as {@link #log}: an update the engine
     * cannot take is logged at warning and dropped — report what must not be lost in the completion.
     */
    default void variables(java.util.Map<String, Object> variables) {
    }

    /** {@link #variables(java.util.Map)} with one variable. */
    default void variable(String name, Object value) {
        var one = new java.util.LinkedHashMap<String, Object>();
        one.put(name, value);
        variables(one);
    }

    /**
     * Who the process this task belongs to runs for: the identity of whoever started it (inherited by
     * sub-processes), with the roles, scopes and allowed claims it held then. Null when the process has none:
     * one started before initiators were kept, or by a caller nothing identified. An identity, never a token.
     *
     * <p>Use it to authorize, audit or personalise by user. Before you trust it from a worker outside the
     * engine's process, turn on task verification: see the security-defaults guide.
     */
    default io.mateu.workflow.security.Initiator initiator() {
        return null;
    }

    /**
     * An access token for {@code audience} on behalf of the user this task's process runs for: an OAuth 2.0 token
     * exchange (RFC 8693) of the engine's signed statement of who that is, done by this worker with its own client
     * ({@code eventconductor.worker.token-exchange.mode=direct}) or by the engine ({@code mode=engine}). Cached in
     * memory until shortly before it expires; never stored. Call it when you need it, not before.
     *
     * @param scopes the scopes to ask for; none for the audience's defaults
     * @throws TaskTokens.NoInitiatorException when the process runs for no user (none, the system or a service)
     * @throws IllegalStateException           when this worker has no token exchange configured
     * @throws io.mateu.workflow.security.signing.TokenExchanger.TokenExchangeException when the identity provider
     *                                         (or the engine) refused
     */
    default String tokenFor(String audience, String... scopes) {
        throw new UnsupportedOperationException("This context gets no tokens");
    }

    /**
     * The W3C trace context the engine dispatched this task in, or null when it sent none. The
     * handler already runs inside it when the worker has a tracing bridge; this is for handing it
     * on by hand — to a call no instrumentation covers, or to a process this task starts.
     */
    default io.mateu.workflow.dtos.TraceContext traceContext() {
        return null;
    }

    /**
     * Reports something the task exchanged — the request it sent, the response it got — for whoever is
     * watching this run. Only a <em>trial</em> run watches ("try a step", see
     * {@link io.mateu.workflow.trial.TaskTrialRunner}): it shows these to the developer next to the mapped
     * outputs. In a real run this is a no-op, so a handler may call it unconditionally. Never pass a
     * credential: redact it first, as a log line would.
     *
     * @param what  what it is: {@code request}, {@code response}
     * @param value a JSON-friendly value (maps, lists, strings, numbers)
     */
    default void observe(String what, Object value) {
    }
}
