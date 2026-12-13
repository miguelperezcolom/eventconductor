package io.mateu.workflow.runner;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.test.Scenario;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Whole runs, as the IDE starts them: a definition file, arguments, what is typed at the console, the exit code. */
class WorkflowRunnerTest {

    private static final String RUNS = "src/test/resources/runs/";

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String typed, String... args) {
        var runner = new WorkflowRunner(new ByteArrayInputStream(typed.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return runner.run(args);
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void aUserTaskIsAnsweredAtTheConsoleAndATimerHappensAtOnce() {
        var exit = run("approved=true\n\n", RUNS + "approval.ec.yaml");

        assertThat(exit).as(output() + err).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
        assertThat(output())
                .contains("▶ workflow 'approval' from")
                .contains("'Approve the request' (USER_TASK) is waiting for a person (form 'approval-form')")
                .contains("✓ approve")
                .contains("⏩ clock")
                .contains("'Tell the requester' (ACTION) is waiting for its worker, which is not in this run")
                .contains("■ COMPLETED")
                .contains("approved = true");
    }

    @Test
    void withoutInputItStopsWhereAPersonIsNeeded() {
        var exit = run("", RUNS + "approval.ec.yaml", "--no-input");

        assertThat(exit).isEqualTo(WorkflowRunner.EXIT_NEEDS_INPUT);
        assertThat(output()).contains("■ stopped, still RUNNING: 'Approve the request' (USER_TASK) is waiting for a person"
                + " and this run takes no input");
    }

    @Test
    void theEndOfTheInputIsNoAnswer() {
        assertThat(run("", RUNS + "approval.ec.yaml")).isEqualTo(WorkflowRunner.EXIT_NEEDS_INPUT);
    }

    @Test
    void anAnswerCanFailTheTaskAndTheProcessEndsInError() {
        var exit = run(":fail NOT_ALLOWED final\n", RUNS + "approval.ec.yaml");

        assertThat(exit).as(output()).isEqualTo(WorkflowRunner.EXIT_ENDED);
        assertThat(output()).contains("✗ approve").contains("■ ERROR");
    }

    @Test
    void abortCancelsTheProcess() {
        var exit = run(":abort\n", RUNS + "approval.ec.yaml");

        assertThat(exit).isEqualTo(WorkflowRunner.EXIT_ABORTED);
        assertThat(output()).contains("■ aborted");
    }

    @Test
    void anHttpCallGoesOutForRealThroughAConnection() throws Exception {
        var path = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            var body = "{\"price\": 120}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var exit = run("", RUNS + "quote.ec.yaml", "--variables", "{\"room\": \"101\"}",
                    "--set", "workflow.http.connections.supplier.base-url=http://127.0.0.1:" + server.getAddress().getPort());

            assertThat(exit).as(output() + err).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
            assertThat(path.get()).isEqualTo("/quotes/101");
            assertThat(output()).contains("✓ ask").contains("price = 120");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aFailureThatRollsBackRunsItsCompensationsBeforeTheRunEnds() {
        var exit = run("\n:fail CARD_DECLINED final\n\n", RUNS + "saga.ec.yaml");

        assertThat(exit).as(output()).isEqualTo(WorkflowRunner.EXIT_ENDED);
        assertThat(output()).contains("✗ pay").contains("'Release the room' (ACTION) is waiting")
                .contains("✓ release").contains("■ COMPENSATED");
    }

    @Test
    void offlineAnHttpCallNothingStubsFails() {
        var exit = run("", RUNS + "quote.ec.yaml", "--offline", "--variables", "{\"room\": \"101\"}");

        assertThat(exit).as(output()).isEqualTo(WorkflowRunner.EXIT_ENDED);
        assertThat(output()).contains("✗ ask").contains("HTTP_CALL step 'ask' has no stub").contains("■ ERROR");
    }

    @Test
    void aConfigFileOfTheProjectIsRead(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            var body = "{\"price\": 99}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var config = directory.resolve("eventconductor-dev.properties");
            Files.writeString(config, "workflow.http.connections.supplier.base-url=http://127.0.0.1:"
                    + server.getAddress().getPort() + "\n");
            var exit = run("", RUNS + "quote.ec.yaml", "--variables", "{\"room\": \"7\"}", "--config", config.toString(),
                    "--config", directory.resolve("missing.properties").toString());

            assertThat(exit).as(output() + err).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
            assertThat(output()).contains("price = 99");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aMessageIsAskedForBeforeItsDeadlineIsLetPass() {
        var exit = run("amount=120\n", RUNS + "payment.ec.yaml");

        assertThat(exit).as(output()).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
        assertThat(output()).contains("'Wait for the payment' (WAIT_FOR_MESSAGE) is waiting for message 'payment-received'")
                .contains("or type :wait")
                .doesNotContain("⏩ clock")
                .contains("amount = 120");
    }

    @Test
    void waitLetsTheDeadlinePassOnce() {
        var exit = run(":wait\n\n", RUNS + "payment.ec.yaml");

        assertThat(exit).as(output()).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
        var output = output();
        assertThat(output).contains("⏩ clock").contains("'Remind the guest' (ACTION) is waiting for its worker");
        // One question about the message: the millisecond after the deadline is not a second one.
        assertThat(output.split("is waiting for message", -1)).hasSize(2);
    }

    @Test
    void withoutInputADeadlineIsHowTheProcessGetsPastAMessage() {
        var exit = run("", RUNS + "payment.ec.yaml", "--no-input");

        assertThat(exit).isEqualTo(WorkflowRunner.EXIT_NEEDS_INPUT);
        assertThat(output()).contains("⏩ clock").contains("'Remind the guest' (ACTION) is waiting for its worker");
    }

    @Test
    void aMessageNoOneSendsWithNoDeadlineStopsTheRunAtOnce() {
        var exit = run("", RUNS + "waits-for-an-event.ec.yaml", "--no-input");

        assertThat(exit).isEqualTo(WorkflowRunner.EXIT_NEEDS_INPUT);
        assertThat(output()).contains("'Wait forever' (WAIT_FOR_MESSAGE) is waiting for message 'never' and this run takes no input")
                .doesNotContain("⏩ clock");
    }

    @Test
    void aScenarioGivesTheAnswersAndItsExpectationsAreChecked() {
        var exit = run("", RUNS + "approval.ec.yaml", "--scenario", RUNS + "approval-scenarios.yaml", "--no-input");

        assertThat(exit).as(output() + err).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
        assertThat(output()).contains("▶ scenario 'approved, then notified a day later'")
                .contains("✓ the scenario's expectations hold");
    }

    @Test
    void aScenarioWhoseExpectationsDoNotHoldEndsTheRunWithOne() {
        var exit = run("", RUNS + "approval.ec.yaml", "--scenario",
                RUNS + "approval-scenarios.yaml#a wrong expectation", "--no-input");

        assertThat(exit).as(output() + err).isEqualTo(WorkflowRunner.EXIT_ENDED);
        assertThat(output()).contains("✗ the scenario's expectations do not hold");
    }

    @Test
    void aRunWrittenAsAScenarioReplaysWithoutAnyone(@TempDir Path directory) throws Exception {
        var recorded = directory.resolve("recorded.yaml");
        assertThat(run("approved=true\n\n", RUNS + "approval.ec.yaml", "--save-scenario", recorded.toString()))
                .isEqualTo(WorkflowRunner.EXIT_COMPLETED);
        var scenario = Scenario.load(recorded.toString()).getFirst();
        assertThat(scenario.workflow()).isEqualTo("approval");
        assertThat(scenario.spec().path("expect").path("status").asText()).isEqualTo("COMPLETED");

        out.reset();
        var exit = run("", RUNS + "approval.ec.yaml", "--scenario", recorded.toString(), "--no-input");

        assertThat(exit).as(output() + err).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
        assertThat(output()).contains("✓ the scenario's expectations hold").doesNotContain("is waiting for");
    }

    @Test
    void aMissingFileOrABadOptionIsExitTwo() {
        assertThat(run("", RUNS + "nowhere.ec.yaml")).isEqualTo(WorkflowRunner.EXIT_INVALID);
        assertThat(err.toString(StandardCharsets.UTF_8)).contains("No definition file at");
        assertThat(run("", "--bogus")).isEqualTo(WorkflowRunner.EXIT_INVALID);
        assertThat(run("", "--help")).isEqualTo(WorkflowRunner.EXIT_COMPLETED);
        assertThat(output()).contains("Usage: workflow-runner");
    }

    @Test
    void aDefinitionThatDoesNotImportIsExitTwo(@TempDir Path directory) throws Exception {
        var broken = directory.resolve("broken.ec.yaml");
        Files.writeString(broken, "name: Broken\nsteps:\n  - { id: a, type: NOT_A_TYPE, name: A }\n");

        assertThat(run("", broken.toString())).isEqualTo(WorkflowRunner.EXIT_INVALID);
    }

    @Test
    void anIdIsTheDeclaredOneOrTheFileNamesWithoutItsExtensions() {
        assertThat(WorkflowRunner.idOf(Path.of(RUNS + "quote.ec.yaml"))).isEqualTo("quote");
        assertThat(WorkflowRunner.idOf(Path.of(RUNS + "approval.ec.yaml"))).isEqualTo("approval");
    }
}
