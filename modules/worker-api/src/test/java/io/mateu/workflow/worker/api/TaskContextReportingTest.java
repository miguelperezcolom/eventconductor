package io.mateu.workflow.worker.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.input.TaskReportLimits;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** What a handler reports while it runs (2.50) reaches the sink — bounded, validated, and never failing the task. */
class TaskContextReportingTest {

    record In(String ref) {}

    record Out(String status) {}

    /** Records the mid-task reports, and can be told to throw on each of them. */
    static final class ReportingSink extends TaskDispatcherTest.RecordingSink {
        final List<String> logs = new ArrayList<>();
        final List<String> resources = new ArrayList<>();
        final List<List<Variable>> variables = new ArrayList<>();
        boolean refuse;

        @Override
        public void logged(TaskExecutionRequested task, MessageType type, String message) {
            if (refuse) throw new IllegalStateException("engine down");
            logs.add(type + ":" + message);
        }

        @Override
        public void resourceCreated(TaskExecutionRequested task, String name, String url) {
            if (refuse) throw new IllegalStateException("engine down");
            resources.add(name + "=" + url);
        }

        @Override
        public void variablesUpdated(TaskExecutionRequested task, List<Variable> variables) {
            if (refuse) throw new ReplyNotAcceptedException("engine down", null);
            this.variables.add(variables);
        }
    }

    private static void run(ReportingSink sink, Consumer<TaskContext> body) {
        run(sink, body, WorkerVariableEncryption.NONE, List.of(new Variable("ref", "A-1")));
    }

    private static void run(ReportingSink sink, Consumer<TaskContext> body, WorkerVariableEncryption encryption,
                            List<Variable> inputs) {
        TaskHandler<In, Out> handler = (in, ctx) -> {
            body.accept(ctx);
            return new Out("done");
        };
        var registry = new TaskRegistry(List.of(new TaskRegistration<>("t", 1, "t.v1", In.class, Out.class, handler)));
        new TaskDispatcher(registry, sink, Cancellations.NONE, false, TaskTracing.NOOP, encryption)
                .dispatch(new TaskExecutionRequested("tx-1", "p-1", "wf", "step", "t@1", inputs));
    }

    @Test
    void log_lines_go_to_the_sink_with_their_level() {
        var sink = new ReportingSink();

        run(sink, ctx -> {
            ctx.log("started");
            ctx.warn("slow upstream");
            ctx.error("one row rejected");
            ctx.log(MessageType.Info, "general");
            ctx.log("   ");
        });

        assertThat(sink.logs).containsExactly("Info:started", "Warning:slow upstream", "Error:one row rejected",
                "Info:general");
        assertThat(sink.completed).hasSize(1);
    }

    @Test
    void progress_still_reports_running_and_now_also_logs_its_message() {
        var sink = new ReportingSink();

        run(sink, ctx -> {
            ctx.progress("half way");
            ctx.progress(null);
        });

        assertThat(sink.running).hasSize(2);
        assertThat(sink.logs).containsExactly("Info:half way");
    }

    @Test
    void a_long_line_is_cut_and_lines_past_the_limit_are_not_sent() {
        var sink = new ReportingSink();

        run(sink, ctx -> {
            ctx.log("x".repeat(TaskReportLimits.MAX_LOG_MESSAGE_LENGTH + 100));
            for (int i = 0; i < TaskReportLimits.MAX_LOG_LINES_PER_TASK + 5; i++) {
                ctx.log("line " + i);
            }
        });

        assertThat(sink.logs).hasSize(TaskReportLimits.MAX_LOG_LINES_PER_TASK);
        assertThat(sink.logs.getFirst()).hasSize("Info:".length() + TaskReportLimits.MAX_LOG_MESSAGE_LENGTH)
                .endsWith("[truncated]");
    }

    @Test
    void only_named_http_links_are_sent_as_resources() {
        var sink = new ReportingSink();

        run(sink, ctx -> {
            ctx.resource("Invoice", "https://example.com/invoice.pdf");
            ctx.resource("Ticket", " http://tickets.local/T-1 ");
            ctx.resource("Evil", "javascript:alert(1)");
            ctx.resource("File", "file:///etc/passwd");
            ctx.resource("Relative", "/docs/1");
            ctx.resource(" ", "https://example.com");
        });

        assertThat(sink.resources).containsExactly("Invoice=https://example.com/invoice.pdf",
                "Ticket=http://tickets.local/T-1");
        assertThat(sink.completed).hasSize(1);
    }

    @Test
    void variables_are_bound_like_outputs() {
        var sink = new ReportingSink();

        run(sink, ctx -> {
            var vars = new LinkedHashMap<String, Object>();
            vars.put("progress", 50);
            vars.put("label", "half");
            vars.put("meta", Map.of("a", 1));
            ctx.variables(vars);
            ctx.variable("stage", "two");
            ctx.variables(Map.of());
        });

        assertThat(sink.variables).hasSize(2);
        assertThat(sink.variables.get(0)).containsExactly(new Variable("progress", "50"), new Variable("label", "half"),
                new Variable("meta", "{\"a\":1}"));
        assertThat(sink.variables.get(1)).containsExactly(new Variable("stage", "two"));
    }

    @Test
    void sensitive_variables_are_sealed_like_the_completion() {
        var keys = WorkerVariableEncryptionTest.keys();
        var properties = new WorkerProperties();
        properties.getEncryption().setSensitiveVariables(List.of("secret*"));
        var sink = new ReportingSink();

        run(sink, ctx -> ctx.variables(Map.of("ref", "A-1", "secretToken", "abc", "plain", "x")),
                properties.workerEncryption(keys), List.of(new Variable("ref", keys.seal("A-1"))));

        var byName = sink.variables.getFirst().stream()
                .collect(java.util.stream.Collectors.toMap(Variable::name, Variable::value));
        assertThat(byName.get("ref")).startsWith("ec:enc:v1:"); // arrived sealed, goes back sealed
        assertThat(byName.get("secretToken")).startsWith("ec:enc:v1:");
        assertThat(byName.get("plain")).isEqualTo("x");
    }

    @Test
    void a_report_the_sink_refuses_never_breaks_the_task() {
        var sink = new ReportingSink();
        sink.refuse = true;

        run(sink, ctx -> {
            ctx.log("a");
            ctx.resource("r", "https://example.com");
            ctx.variable("v", "1");
        });

        assertThat(sink.failed).isEmpty();
        assertThat(sink.completed).hasSize(1);
    }

    @Test
    void the_transaction_aware_sink_passes_the_reports_through_at_once() {
        var delegate = new ReportingSink();
        var sink = new TransactionAwareReplySink(delegate);
        var task = new TaskExecutionRequested("tx", "p", "wf", "s", "t@1", List.of());

        sink.logged(task, MessageType.Info, "hi");
        sink.resourceCreated(task, "n", "https://e.com");
        sink.variablesUpdated(task, List.of(new Variable("a", "1")));

        assertThat(delegate.logs).containsExactly("Info:hi");
        assertThat(delegate.resources).containsExactly("n=https://e.com");
        assertThat(delegate.variables).hasSize(1);
    }
}
