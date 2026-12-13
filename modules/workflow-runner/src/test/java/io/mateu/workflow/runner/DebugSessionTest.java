package io.mateu.workflow.runner;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.mateu.workflow.runner.DapClient.args;
import static org.assertj.core.api.Assertions.assertThat;

/** A debugger driving a run over DAP, as the IDE plugins do. */
class DebugSessionTest {

    private static final String APPROVAL = "src/test/resources/runs/approval.ec.yaml";

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private record Started(CompletableFuture<Integer> exit, DapClient client) {
    }

    private Started start(String... args) throws Exception {
        int port;
        try (var probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        var all = new java.util.ArrayList<>(java.util.List.of(args));
        all.add("--debug");
        all.add(String.valueOf(port));
        var runner = new WorkflowRunner(InputStream.nullInputStream(), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        var exit = CompletableFuture.supplyAsync(() -> runner.run(all.toArray(String[]::new)));
        return new Started(exit, new DapClient(port));
    }

    private static void handshake(DapClient client) throws Exception {
        var initialize = client.request("initialize", args().put("adapterID", "eventconductor"));
        assertThat(initialize.path("success").asBoolean()).isTrue();
        assertThat(initialize.path("body").path("supportsFunctionBreakpoints").asBoolean()).isTrue();
        client.awaitEvent("initialized");
        assertThat(client.request("launch", args()).path("success").asBoolean()).isTrue();
    }

    @Test
    void aBreakpointOnALineStopsTheRunBeforeItsStepAndTheStateCanBeReadAndChanged() throws Exception {
        var started = start(APPROVAL);
        try (var client = started.client()) {
            handshake(client);
            var path = Path.of(APPROVAL).toAbsolutePath().toString();
            var breakpoints = args();
            breakpoints.putObject("source").put("path", path);
            breakpoints.putArray("breakpoints").addObject().put("line", 6);   // inside 'approve'
            breakpoints.withArray("breakpoints").addObject().put("line", 2);  // the name: no step
            var set = client.request("setBreakpoints", breakpoints);
            assertThat(set.path("body").path("breakpoints").get(0).path("verified").asBoolean()).isTrue();
            assertThat(set.path("body").path("breakpoints").get(0).path("line").asInt()).isEqualTo(5);
            assertThat(set.path("body").path("breakpoints").get(1).path("verified").asBoolean()).isFalse();
            client.request("configurationDone", null);

            var stopped = client.awaitEvent("stopped");
            assertThat(stopped.path("body").path("reason").asText()).isEqualTo("breakpoint");
            assertThat(stopped.path("body").path("description").asText()).contains("'Approve the request' (USER_TASK)");
            var thread = stopped.path("body").path("threadId").asInt();

            var threads = client.request("threads", null).path("body").path("threads");
            assertThat(threads.get(0).path("name").asText()).startsWith("approval (");

            var frames = client.request("stackTrace", args().put("threadId", thread)).path("body").path("stackFrames");
            assertThat(frames.get(0).path("name").asText()).isEqualTo("'Approve the request' (USER_TASK)");
            assertThat(frames.get(0).path("line").asInt()).isEqualTo(5);
            assertThat(frames.get(0).path("source").path("path").asText()).isEqualTo(path);
            assertThat(frames.get(1).path("name").asText()).isEqualTo("'Request received' (START)");

            var scopes = client.request("scopes", args().put("frameId", frames.get(0).path("id").asInt()))
                    .path("body").path("scopes");
            assertThat(scopes.findValuesAsText("name")).contains("Variables", "Step");
            var variablesRef = scopes.get(0).path("variablesReference").asInt();
            var stepRef = scopes.get(1).path("variablesReference").asInt();
            var stepFields = client.request("variables", args().put("variablesReference", stepRef))
                    .path("body").path("variables");
            assertThat(names(stepFields)).contains("id", "name", "type", "status");

            var set1 = client.request("setVariable", args().put("variablesReference", variablesRef)
                    .put("name", "guest").put("value", "{\"name\": \"Ann\", \"vip\": true}"));
            assertThat(set1.path("success").asBoolean()).as(set1.toString()).isTrue();
            var variables = client.request("variables", args().put("variablesReference", variablesRef))
                    .path("body").path("variables");
            var guest = find(variables, "guest");
            assertThat(guest.path("variablesReference").asInt()).isPositive();
            var guestFields = client.request("variables", args().put("variablesReference",
                    guest.path("variablesReference").asInt())).path("body").path("variables");
            assertThat(find(guestFields, "name").path("value").asText()).isEqualTo("Ann");

            var evaluated = client.request("evaluate", args().put("expression", "guest.name")
                    .put("context", "watch").put("frameId", frames.get(0).path("id").asInt()));
            assertThat(evaluated.path("body").path("result").asText()).as(evaluated.toString()).isEqualTo("Ann");

            client.request("continue", args().put("threadId", thread));
            // The run now waits for the USER_TASK's answer: the REPL gives it.
            client.awaitEvent("output");
            waitUntil(() -> out.toString(StandardCharsets.UTF_8).contains("is waiting for a person"));
            var answer = answer(client, "approved=false");
            assertThat(answer.path("success").asBoolean()).as(answer.toString()).isTrue();

            var exited = client.awaitEvent("exited");
            assertThat(exited.path("body").path("exitCode").asInt()).isEqualTo(0);
            client.awaitEvent("terminated");
        }
        assertThat(started.exit().get(30, TimeUnit.SECONDS)).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
        assertThat(out.toString(StandardCharsets.UTF_8)).startsWith(WorkflowRunner.LISTENING)
                .contains("guest = {\"name\":\"Ann\",\"vip\":true}");
    }

    @Test
    void stepOverGoesFromStepToStepAndAFunctionBreakpointIsAStepId() throws Exception {
        var started = start(APPROVAL, "--no-input");
        try (var client = started.client()) {
            handshake(client);
            var function = args();
            function.putArray("breakpoints").addObject().put("name", "start");
            function.withArray("breakpoints").addObject().put("name", "nope");
            var set = client.request("setFunctionBreakpoints", function).path("body").path("breakpoints");
            assertThat(set.get(0).path("verified").asBoolean()).isTrue();
            assertThat(set.get(1).path("verified").asBoolean()).isFalse();
            client.request("configurationDone", null);

            var first = client.awaitEvent("stopped");
            assertThat(first.path("body").path("reason").asText()).isEqualTo("function breakpoint");
            assertThat(first.path("body").path("description").asText()).contains("'Request received'");
            client.request("next", args().put("threadId", 1));
            var second = client.awaitEvent("stopped");
            assertThat(second.path("body").path("reason").asText()).isEqualTo("step");
            assertThat(second.path("body").path("description").asText()).contains("'Approve the request'");
            client.request("continue", args().put("threadId", 1));
            assertThat(client.awaitEvent("exited").path("body").path("exitCode").asInt())
                    .isEqualTo(WorkflowRunner.EXIT_NEEDS_INPUT);
            assertThat(client.allEvents).anySatisfy(event -> {
                assertThat(event.path("event").asText()).isEqualTo("eventconductor.step");
                assertThat(event.path("body").path("stepId").asText()).isEqualTo("approve");
            });
        }
        assertThat(started.exit().get(30, TimeUnit.SECONDS)).isEqualTo(WorkflowRunner.EXIT_NEEDS_INPUT);
    }

    @Test
    void aConditionAndAFailureFilterDecideWhereItStops() throws Exception {
        var started = start(APPROVAL);
        try (var client = started.client()) {
            handshake(client);
            var function = args();
            function.putArray("breakpoints").addObject().put("name", "notify").put("condition", "approved == true");
            client.request("setFunctionBreakpoints", function);
            var exceptions = args();
            exceptions.putArray("filters").add("failure");
            client.request("setExceptionBreakpoints", exceptions);
            client.request("configurationDone", null);

            waitUntil(() -> out.toString(StandardCharsets.UTF_8).contains("is waiting for a person"));
            answer(client, "approved=true");
            var atNotify = client.awaitEvent("stopped");
            assertThat(atNotify.path("body").path("description").asText()).contains("'Tell the requester'");
            client.request("continue", args().put("threadId", 1));

            waitUntil(() -> out.toString(StandardCharsets.UTF_8).contains("is waiting for its worker"));
            answer(client, ":fail NO_MAIL final");
            var failed = client.awaitEvent("stopped");
            assertThat(failed.path("body").path("reason").asText()).isEqualTo("exception");
            assertThat(failed.path("body").path("description").asText()).contains("'Tell the requester' (ACTION) failed");
            client.request("continue", args().put("threadId", 1));
            assertThat(client.awaitEvent("exited").path("body").path("exitCode").asInt()).isEqualTo(WorkflowRunner.EXIT_ENDED);
        }
        assertThat(started.exit().get(30, TimeUnit.SECONDS)).isEqualTo(WorkflowRunner.EXIT_ENDED);
    }

    @Test
    void noDebugIgnoresBreakpointsAndTerminateEndsTheRun() throws Exception {
        var started = start(APPROVAL);
        try (var client = started.client()) {
            client.request("initialize", args());
            client.request("launch", args().put("noDebug", true));
            var function = args();
            function.putArray("breakpoints").addObject().put("name", "approve");
            client.request("setFunctionBreakpoints", function);
            client.request("configurationDone", null);
            waitUntil(() -> out.toString(StandardCharsets.UTF_8).contains("is waiting for a person"));
            assertThat(client.allEvents).noneSatisfy(event -> assertThat(event.path("event").asText()).isEqualTo("stopped"));
            client.request("terminate", args());
            assertThat(client.awaitEvent("exited").path("body").path("exitCode").asInt()).isEqualTo(WorkflowRunner.EXIT_ABORTED);
        }
        assertThat(started.exit().get(30, TimeUnit.SECONDS)).isEqualTo(WorkflowRunner.EXIT_ABORTED);
    }

    @Test
    void hitConditions() {
        assertThat(DebugSession.hitConditionHolds(null, 1)).isTrue();
        assertThat(DebugSession.hitConditionHolds("3", 2)).isFalse();
        assertThat(DebugSession.hitConditionHolds("3", 3)).isTrue();
        assertThat(DebugSession.hitConditionHolds(">= 2", 2)).isTrue();
        assertThat(DebugSession.hitConditionHolds("> 2", 2)).isFalse();
        assertThat(DebugSession.hitConditionHolds("% 2", 4)).isTrue();
        assertThat(DebugSession.hitConditionHolds("== 1", 1)).isTrue();
        assertThat(DebugSession.hitConditionHolds("x", 1)).isTrue();
    }

    @Test
    void stepLinesMapEveryLineOfAStepsItemToIt() {
        var lines = StepLines.of(Path.of(APPROVAL));
        assertThat(lines.lineOf("start")).isEqualTo(4);
        assertThat(lines.lineOf("approve")).isEqualTo(5);
        assertThat(lines.at(4).orElseThrow().stepId()).isEqualTo("start");
        assertThat(lines.at(9).orElseThrow().stepId()).isEqualTo("approve");
        assertThat(lines.at(10).orElseThrow().stepId()).isEqualTo("decision");
        assertThat(lines.at(1)).isEmpty();
        var json = StepLines.parse(Path.of("x.json"), "{\n \"steps\": [\n  {\"id\": \"a\"},\n  {\n   \"name\": \"B\",\n   \"id\": \"b\"\n  }\n ]\n}");
        assertThat(json.lineOf("a")).isEqualTo(3);
        assertThat(json.lineOf("b")).isEqualTo(6);
        assertThat(json.at(5).orElseThrow().stepId()).isEqualTo("b");
    }

    private static java.util.List<String> names(JsonNode variables) {
        var names = new java.util.ArrayList<String>();
        variables.forEach(variable -> names.add(variable.path("name").asText()));
        return names;
    }

    private static JsonNode find(JsonNode variables, String name) {
        for (var variable : variables) {
            if (name.equals(variable.path("name").asText())) {
                return variable;
            }
        }
        throw new AssertionError("No variable " + name + " in " + variables);
    }

    /**
     * Types an answer in the REPL. The run prints that it is waiting a moment before it starts reading, and an
     * answer sent in between is refused ("Not stopped at a step"), not queued: retry until the run takes it.
     */
    private JsonNode answer(DapClient client, String text) throws InterruptedException {
        var deadline = System.currentTimeMillis() + 30_000;
        while (true) {
            var response = client.request("evaluate", args().put("expression", text).put("context", "repl"));
            if (response.path("success").asBoolean() || System.currentTimeMillis() > deadline) {
                return response;
            }
            Thread.sleep(20);
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        var deadline = System.currentTimeMillis() + 30_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting");
            }
            Thread.sleep(20);
        }
    }
}
