package io.mateu.workflow.worker.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.input.TaskReportLimits;
import io.mateu.workflow.worker.FailureMarkers;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs one dispatched task end to end, the same way in every transport: resolve the handler, bind
 * the variables into its input, invoke it, and answer the engine — turning outcomes into replies so
 * the adapters (Kafka, embedded) only have to deliver an inbound event and provide a
 * {@link TaskReplySink}. Plain object, no Spring, no broker.
 *
 * <p>Outcome mapping:
 * <ul>
 *   <li>handler returns → {@code completed} with the output variables;</li>
 *   <li>{@link TaskFailure} (a declared business error) → {@code failed} with its code as reason;</li>
 *   <li>a binding error, or any other exception → {@code failed} with a clear reason (the engine
 *       then retries per the step's {@code retries});</li>
 *   <li>a {@link java.lang.Error} from the handler — a class that does not load, a stack overflow, a failed
 *       {@code assert} — → {@code failed} the same way, as the embedded worker does. Left unreported, the
 *       task had no answer at all: over a leased queue it came back at every lease expiry and the handler
 *       ran again, for ever. It is an ordinary failure (the step's {@code retries} apply): a
 *       {@code NoClassDefFoundError} is often one badly built worker among good ones, and the retry may land
 *       on another. A {@link VirtualMachineError} other than a stack overflow (out of memory, an internal
 *       error) is reported and then rethrown: the JVM is not well, and whoever runs the worker should
 *       know;</li>
 *   <li>{@link ReplyNotAcceptedException} from the sink → propagated, so the caller can have the
 *       task redelivered rather than lost.</li>
 * </ul>
 * Handler lookup follows {@link TaskRegistry}'s precedence (taskId, then stepId when the taskId is
 * blank); variables are typed by the input's declared types (see {@code VariableBinding}).
 *
 * <p>Cancellation is claimed before starting and again before replying (decision: a cancellation that
 * overtakes or races the task still stops it); the handler can also poll it via the context.
 */
public final class TaskDispatcher {

    private static final Logger log = LoggerFactory.getLogger(TaskDispatcher.class);

    private final TaskRegistry registry;
    private final TaskReplySink sink;
    private final Cancellations cancellations;
    private final VariableBinding binding;
    private final boolean strict;
    private final TaskTracing tracing;
    private final WorkerVariableEncryption encryption;
    /** Checks each task is one the engine dispatched (TaskAssertionVerifier); null checks nothing. */
    private volatile io.mateu.workflow.security.signing.TaskAssertionVerifier assertions;

    /** Where {@link TaskContext#tokenFor} gets its tokens; {@link TaskTokens#NONE} until configured. */
    private volatile TaskTokens tokens = TaskTokens.NONE;

    /** This dispatcher, getting tokens on behalf of a task's initiator from {@code tokens} (null: none). */
    public TaskDispatcher withTokens(TaskTokens tokens) {
        this.tokens = tokens == null ? TaskTokens.NONE : tokens;
        return this;
    }

    /** This dispatcher, checking every task's engine assertion first (see {@link #legitimate}). */
    public TaskDispatcher verifyingAssertions(io.mateu.workflow.security.signing.TaskAssertionVerifier assertions) {
        this.assertions = assertions;
        return this;
    }

    /** A dispatcher binding variables with the SDK's own mapper (see {@code VariableBinding}). */
    public TaskDispatcher(TaskRegistry registry, TaskReplySink sink, Cancellations cancellations,
                          boolean strict, TaskTracing tracing) {
        this(registry, sink, cancellations, null, strict, tracing);
    }

    /** {@link #TaskDispatcher(TaskRegistry, TaskReplySink, Cancellations, boolean, TaskTracing)} with the worker's keys. */
    public TaskDispatcher(TaskRegistry registry, TaskReplySink sink, Cancellations cancellations,
                          boolean strict, TaskTracing tracing, WorkerVariableEncryption encryption) {
        this(registry, sink, cancellations, null, strict, tracing, encryption);
    }

    /**
     * @param mapper the mapper to bind variables with; null (recommended) for the SDK's own, which
     *               reads {@code java.time} types and ignores variables the input does not declare.
     *               The application's {@code ObjectMapper} bean is deliberately not used.
     */
    public TaskDispatcher(TaskRegistry registry, TaskReplySink sink, Cancellations cancellations,
                          ObjectMapper mapper, boolean strict) {
        this(registry, sink, cancellations, mapper, strict, TaskTracing.NOOP);
    }

    public TaskDispatcher(TaskRegistry registry, TaskReplySink sink, Cancellations cancellations,
                          ObjectMapper mapper, boolean strict, TaskTracing tracing) {
        this(registry, sink, cancellations, mapper, strict, tracing, WorkerVariableEncryption.NONE);
    }

    /**
     * With the worker's keys: sealed inputs are opened before the handler binds them, and the outputs named
     * like them (or configured sensitive) sealed before the reply (see {@link WorkerVariableEncryption}).
     */
    public TaskDispatcher(TaskRegistry registry, TaskReplySink sink, Cancellations cancellations,
                          ObjectMapper mapper, boolean strict, TaskTracing tracing,
                          WorkerVariableEncryption encryption) {
        this.encryption = encryption == null ? WorkerVariableEncryption.NONE : encryption;
        this.registry = registry;
        this.sink = sink;
        this.cancellations = cancellations == null ? Cancellations.NONE : cancellations;
        this.binding = new VariableBinding(mapper);
        this.strict = strict;
        this.tracing = tracing == null ? TaskTracing.NOOP : tracing;
    }

    public void dispatch(TaskExecutionRequested task) {
        dispatch(task, null);
    }

    /**
     * {@link #dispatch(TaskExecutionRequested)} inside the trace the engine dispatched the task in:
     * the handler and its reply run as a child of the engine's span (see {@link TaskTracing}).
     *
     * @param traceContext the W3C context from the task's transport headers; null when there is none
     */
    public void dispatch(TaskExecutionRequested task, io.mateu.workflow.dtos.TraceContext traceContext) {
        tracing.run(task, traceContext, () -> run(task, traceContext));
    }

    /**
     * Whether to run {@code task}: under {@code enforce} only a task whose engine assertion verifies; one that
     * does not is answered with a final {@code TASK_ASSERTION_INVALID} failure and nothing runs. Under {@code warn}
     * it runs, with a warning. A task this worker already did that arrives again with the same assertion is not run
     * again, in either mode.
     */
    private io.mateu.workflow.security.signing.TaskAssertionVerifier.Result legitimate(TaskExecutionRequested task) {
        var verifier = assertions;
        if (verifier == null || verifier.mode() == io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode.OFF) {
            return null;
        }
        return verifier.verify(task);
    }

    private void run(TaskExecutionRequested task, io.mateu.workflow.dtos.TraceContext traceContext) {
        var check = legitimate(task);
        if (check != null && !check.valid()) {
            var verifier = assertions;
            if (check.outcome() == io.mateu.workflow.security.signing.TaskAssertionVerifier.Outcome.ALREADY_DONE) {
                log.warn("Task {} arrived again with an assertion already done here ({}): not run again.",
                        task.taskExecutionId(), check.reason());
                return;
            }
            if (verifier.mode() == io.mateu.workflow.security.signing.TaskAssertionVerifier.Mode.ENFORCE) {
                log.error("Refused task {} (step '{}' of process {}): {} {}", task.taskExecutionId(), task.stepId(),
                        task.processId(), io.mateu.workflow.security.signing.TaskAssertionVerifier.CODE, check.reason());
                sink.failed(task, List.of(), io.mateu.workflow.worker.FailureMarkers.nonRetryable(
                        io.mateu.workflow.security.signing.TaskAssertionVerifier.CODE + ": " + check.reason()));
                return;
            }
            log.warn("Task {} would be refused ({} {}) — run anyway (task-assertions mode warn)",
                    task.taskExecutionId(), io.mateu.workflow.security.signing.TaskAssertionVerifier.CODE, check.reason());
        }
        try {
            execute(task, traceContext);
        } finally {
            if (check != null && check.jti() != null) assertions.done(check.jti());
        }
    }

    private void execute(TaskExecutionRequested task, io.mateu.workflow.dtos.TraceContext traceContext) {
        var registration = registry.resolve(task.taskId(), task.stepId());
        if (registration == null) {
            var which = task.taskId() != null && !task.taskId().isBlank()
                    ? "task '" + task.taskId() + "'" : "step '" + task.stepId() + "'";
            if (strict) {
                sink.failed(task, List.of(), "No task handler registered for " + which + ".");
            } else {
                log.warn("No task handler registered for {} — ignoring (set eventconductor.worker.strict"
                        + "=true to fail instead).", which);
            }
            return;
        }

        if (cancellations.claim(task.taskExecutionId(), task.attempt())) {
            log.info("Task {} was cancelled before it started.", task.taskExecutionId());
            return;
        }

        Object input;
        WorkerVariableEncryption.Opened opened;
        try {
            opened = encryption.open(task.variables());
            input = binding.toInput(opened.variables(), registration.inputType());
        } catch (VariableBinding.BindingException | io.mateu.workflow.crypto.VariableDecryptionException e) {
            sink.failed(task, List.of(), e.getMessage());
            return;
        }

        Object output;
        try {
            output = invoke(registration, input, contextFor(task, traceContext, opened.sealedNames()));
        } catch (TaskFailure failure) {
            List<Variable> reported;
            try {
                reported = failure.reported().isEmpty() ? List.of() : binding.toVariables(failure.reported());
            } catch (VariableBinding.BindingException e) {
                reported = List.of();
            }
            sink.failed(task, reported, FailureMarkers.fitting(failure.reason()));
            return;
        } catch (ReplyNotAcceptedException redelivery) {
            throw redelivery;
        } catch (Exception e) {
            sink.failed(task, List.of(), FailureMarkers.fitting(e.toString()));
            return;
        } catch (Throwable error) {
            // An Error is the handler's failure too. Not reporting it leaves the task without an answer.
            log.error("The handler of task {} (step '{}' of process {}) threw an Error; the task is reported "
                    + "failed", task.taskExecutionId(), task.stepId(), task.processId(), error);
            sink.failed(task, List.of(), FailureMarkers.fitting(error.toString()));
            if (error instanceof VirtualMachineError fatal && !(error instanceof StackOverflowError)) {
                throw fatal;
            }
            return;
        }

        List<Variable> variables;
        try {
            variables = binding.toVariables(output);
        } catch (VariableBinding.BindingException e) {
            sink.failed(task, List.of(), e.getMessage());
            return;
        }

        if (cancellations.claim(task.taskExecutionId(), task.attempt())) {
            log.info("Task {} was cancelled while it ran — not reporting it done.", task.taskExecutionId());
            return;
        }
        sink.completed(task, encryption.seal(variables, opened.sealedNames()));
    }

    @SuppressWarnings("unchecked")
    private Object invoke(TaskRegistration<?, ?> registration, Object input, TaskContext context)
            throws Exception {
        return ((TaskHandler<Object, Object>) registration.handler()).handle(input, context);
    }

    private TaskContext contextFor(TaskExecutionRequested task, io.mateu.workflow.dtos.TraceContext traceContext,
                                   java.util.Set<String> sealedNames) {
        return new Context(task, traceContext, sealedNames);
    }

    /**
     * The context of one task attempt. The mid-task reports (log lines, resources, variables) are bounded
     * here, per attempt, by {@link TaskReportLimits}, and never fail the task: whatever the sink throws for one
     * of them is logged and swallowed — a report is visibility, the task's answer is the outcome.
     */
    private final class Context implements TaskContext {
        private final TaskExecutionRequested task;
        private final io.mateu.workflow.dtos.TraceContext traceContext;
        private final java.util.Set<String> sealedNames;
        private final AtomicInteger logLines = new AtomicInteger();
        private final AtomicInteger resources = new AtomicInteger();
        private final AtomicInteger variableUpdates = new AtomicInteger();

        Context(TaskExecutionRequested task, io.mateu.workflow.dtos.TraceContext traceContext,
                java.util.Set<String> sealedNames) {
            this.task = task;
            this.traceContext = traceContext;
            this.sealedNames = sealedNames;
        }

        public io.mateu.workflow.dtos.TraceContext traceContext() {
            return traceContext;
        }

        public String taskExecutionId() {
            return task.taskExecutionId();
        }

        public String processId() {
            return task.processId();
        }

        public String workflowDefinitionId() {
            return task.workflowDefinitionId();
        }

        public String stepId() {
            return task.stepId();
        }

        public String tokenFor(String audience, String... scopes) {
            return tokens.tokenFor(task, audience, scopes == null ? List.of() : List.of(scopes));
        }

        @Override
        public io.mateu.workflow.security.Initiator initiator() {
            return task.initiator();
        }

        public boolean isCancelled() {
            return cancellations.isCancelled(task.taskExecutionId(), task.attempt());
        }

        public void observe(String what, Object value) {
            sink.observed(task, what, value);
        }

        public void progress(String message) {
            if (message != null && !message.isBlank()) {
                log.debug("Task {} progress: {}", task.taskExecutionId(), message);
                log(MessageType.Info, message);
            }
            sink.running(task);
        }

        public void log(MessageType type, String message) {
            if (message == null || message.isBlank()) {
                return;
            }
            if (overLimit(logLines, TaskReportLimits.MAX_LOG_LINES_PER_TASK, "log lines")) {
                return;
            }
            var level = type == null ? MessageType.Info : type;
            report("log line", () -> sink.logged(task, level, TaskReportLimits.truncate(message)));
        }

        public void resource(String name, String url) {
            try {
                TaskReportLimits.checkResource(name, url);
            } catch (InputLimits.InputRejectedException e) {
                log.warn("Task {}: resource '{}' not reported: {}", task.taskExecutionId(), name, e.getMessage());
                return;
            }
            if (overLimit(resources, TaskReportLimits.MAX_RESOURCES_PER_TASK, "resources")) {
                return;
            }
            report("resource", () -> sink.resourceCreated(task, name.strip(), url.strip()));
        }

        public void variables(Map<String, Object> variables) {
            if (variables == null || variables.isEmpty()) {
                return;
            }
            List<Variable> bound;
            try {
                bound = binding.toVariables(variables);
            } catch (VariableBinding.BindingException e) {
                log.warn("Task {}: variables {} not reported: {}", task.taskExecutionId(), variables.keySet(),
                        e.getMessage());
                return;
            }
            if (overLimit(variableUpdates, TaskReportLimits.MAX_VARIABLE_UPDATES_PER_TASK, "variable updates")) {
                return;
            }
            var sealed = encryption.seal(bound, sealedNames);
            report("variable update " + variables.keySet(), () -> sink.variablesUpdated(task, sealed));
        }

        /** Whether this report is one too many; says so once, when the limit is first reached. */
        private boolean overLimit(AtomicInteger count, int limit, String what) {
            var n = count.incrementAndGet();
            if (n == limit + 1) {
                log.warn("Task {} reached the limit of {} {} per attempt; further ones are not sent",
                        task.taskExecutionId(), limit, what);
            }
            return n > limit;
        }

        private void report(String what, Runnable send) {
            try {
                send.run();
            } catch (RuntimeException e) {
                log.warn("Task {}: the engine did not take a {} ({}); dropped", task.taskExecutionId(), what,
                        e.toString());
            }
        }
    }
}
