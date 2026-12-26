package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** What a worker answered, and who a message was for, through outages and failures around them. */
class MongoAnswersAndDeliveriesTest {

    static final String[] SHORT = {"--workflow.mongo.outbox.inline-grace-ms=1500", "--workflow.mongo.outbox.claim-lease-ms=1500"};
    final List<ConfigurableApplicationContext> nodes = new ArrayList<>();
    final String database = MongoNodes.freshDatabase();

    private ConfigurableApplicationContext node(String name, String... extra) {
        var node = MongoNodes.node(name, database, null, extra);
        nodes.add(node);
        return node;
    }

    @AfterEach
    void down() {
        MongoNodes.mend();
        nodes.forEach(ConfigurableApplicationContext::close);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    // ── one delivery, two waits ──────────────────────────────────────────────────

    private void sameDeliveryTwice(boolean theNextStepFailsOnce) {
        var node = node("a", SHORT);
        Definitions.deploy(node.getBean(WorkflowDefinitionRepository.class), """
                id: own-two-waits
                name: two waits
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: wait1, type: WAIT_FOR_MESSAGE, name: w1, messageName: own-paid, correlationExpression: businessKey, buffer: PT1H, preconditionStepId: start}
                  - {id: work, type: ACTION, name: w, topic: work, preconditionStepId: wait1}
                  - {id: wait2, type: WAIT_FOR_MESSAGE, name: w2, messageName: own-paid, correlationExpression: businessKey, buffer: PT1H, preconditionStepId: work}
                  - {id: end, type: END, name: e, preconditionStepId: wait2}
                """);
        MongoNodes.worker(node).on("work", (request, callback, n) -> {
            if (theNextStepFailsOnce && n == 1) {
                throw new org.springframework.dao.DataAccessResourceFailureException("the worker's own database is away");
            }
            callback.complete();
        });
        var message = new MessageReceived("own-paid", "k", List.of(), null, null, "payment-1");
        node.getBean(ProcessUpstreamEventUseCase.class).handle(new ProcessUpstreamEventCommand(message));
        try {
            MongoNodes.start(node, "own-two-waits", "k");
        } catch (RuntimeException e) {
            // the relay goes on
        }
        await().atMost(Duration.ofSeconds(20)).until(() -> MongoNodes.step(node, "k", "wait2").getStatus() == StepExecutionStatus.PENDING);
        assertThat(MongoNodes.step(node, "k", "wait1").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        node.getBean(ProcessUpstreamEventUseCase.class).handle(new ProcessUpstreamEventCommand(message));
        sleep(1000);
        assertThat(MongoNodes.step(node, "k", "wait2").getStatus()).as("the second wait, after the first one's message came again")
                .isEqualTo(StepExecutionStatus.PENDING);
    }

    @Test
    void controlTheSameDeliveryTwiceCompletesOneWait() {
        sameDeliveryTwice(false);
    }

    @Test
    void theSameDeliveryTwiceCompletesOneWaitAlsoWhenTheNextStepFailedAtFirst() {
        sameDeliveryTwice(true);
    }

    // ── an answer the store could not take ───────────────────────────────────────

    private static void outage(String node) {
        MongoNodes.database("admin").runCommand(new Document("configureFailPoint", "failCommand").append("mode", "alwaysOn")
                .append("data", new Document("failCommands", List.of("update", "find", "findAndModify", "insert", "delete", "aggregate"))
                        .append("closeConnection", true).append("appName", node)));
    }

    private void databaseAwayAsTheSecondWorkerAnswers(long millis, String... settings) {
        var node = node("a", settings);
        MongoNodes.worker(node).on("s2", (request, callback, n) -> {
            if (n == 1) {
                outage("a");
                CompletableFuture.runAsync(() -> {
                    sleep(millis);
                    MongoNodes.mend();
                });
            }
            callback.complete();
        });
        try {
            MongoNodes.start(node, "sequential-3", "away");
        } catch (RuntimeException e) {
            // goes on by itself
        }
        sleep(millis);
        await().atMost(Duration.ofSeconds(90)).ignoreExceptions().until(() ->
                MongoNodes.process(node, "away").getStatus() == ProcessStatus.COMPLETED);
        sleep(2000);
        assertThat(MongoNodes.worker(node).invocationsOf("s2")).as("times the worker whose answer was kept ran").isEqualTo(1);
    }

    @Test
    void theAnswerIsKeptThroughAnOutageAndTheWorkerRunsOnce() {
        databaseAwayAsTheSecondWorkerAnswers(6_000, SHORT);
    }

    @Test
    void theSameWhenTheOutageOutlivesTheGraceByFar() {
        databaseAwayAsTheSecondWorkerAnswers(Long.getLong("e2e.outage.ms", 9_000), Boolean.getBoolean("e2e.outage.defaults")
                ? new String[0] : new String[] {"--workflow.mongo.outbox.inline-grace-ms=3000", "--workflow.mongo.outbox.claim-lease-ms=3000"});
    }

    /** The node cannot store the answer for a while (its writes to the steps fail) and is stopped, in order, meanwhile. */
    private void stoppedBeforeTheAnswerIsStored(String stepId) {
        var a = node("a", SHORT[0], SHORT[1], "--workflow.mongo.process-lock-lease-seconds=5");
        MongoNodes.worker(a).on(stepId, (request, callback, n) -> {
            MongoNodes.database("admin").runCommand(new Document("configureFailPoint", "failCommand").append("mode", "alwaysOn")
                    .append("data", new Document("failCommands", List.of("update")).append("closeConnection", true)
                            .append("namespace", database + ".ec_step_execution").append("appName", "a")));
            callback.complete();
        });
        try {
            MongoNodes.start(a, "sequential-3", "stopped");
        } catch (RuntimeException e) {
            // goes on by itself
        }
        a.close();
        nodes.remove(a);
        MongoNodes.mend();
        // What the stopped node had of the process is waited for as long as its lease says.
        var b = node("b", SHORT);
        try {
            await().atMost(Duration.ofSeconds(30)).until(() -> MongoNodes.process(b, "stopped").getStatus() == ProcessStatus.COMPLETED);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError("30 s later the process is " + MongoNodes.process(b, "stopped").getStatus() + ", its step "
                    + MongoNodes.step(b, "stopped", stepId).getStatus() + ", and the outbox has "
                    + MongoNodes.database(database).getCollection("ec_outbox").countDocuments() + " messages");
        }
    }

    @Test
    void controlTheFirstWorkersAnswerIsNotLostWithTheNode() {
        stoppedBeforeTheAnswerIsStored("s1");
    }

    @Test
    void theSecondWorkersAnswerIsNotLostWithTheNode() {
        stoppedBeforeTheAnswerIsStored("s2");
    }

    // ── variables that do not fit, and the compensation ──────────────────────────

    @Test
    void aSagaWhoseVariablesDoNotFitStillEnds() {
        aSagaWhoseVariablesDoNotFit(3);
    }

    /** Its compensation is started another way: there is nothing of the step's own to give it. */
    @Test
    void theSameWhenTheStepToUndoReportedNothing() {
        aSagaWhoseVariablesDoNotFit(0);
    }

    private void aSagaWhoseVariablesDoNotFit(int megabytesOfTheFirst) {
        var node = node("a", SHORT);
        Definitions.deploy(node.getBean(WorkflowDefinitionRepository.class), """
                id: own-big-saga
                name: big saga
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: book, type: ACTION, name: b, topic: work, compensable: true, compensationStepId: unbook, preconditionStepId: start}
                  - {id: grow, type: ACTION, name: g, topic: work, preconditionStepId: book}
                  - {id: more, type: ACTION, name: m, topic: work, preconditionStepId: grow}
                  - {id: end, type: END, name: e, preconditionStepId: more}
                  - {id: unbook, type: ACTION, name: u, topic: work}
                """);
        for (var stepId : List.of("book", "grow")) {
            MongoNodes.worker(node).on(stepId, TestWorker.succeed(IntStream.range(0, "book".equals(stepId) ? megabytesOfTheFirst : 10 - megabytesOfTheFirst)
                    .mapToObj(i -> TestWorker.var(stepId + i, "x".repeat(1_000_000)))
                    .toArray(io.mateu.workflow.domain.aggregates.Variable[]::new)));
        }
        try {
            MongoNodes.start(node, "own-big-saga", "big");
        } catch (RuntimeException e) {
            // goes on by itself
        }
        try {
            await().atMost(Duration.ofSeconds(30)).until(() -> List.of(ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED)
                    .contains(MongoNodes.process(node, "big").getStatus()));
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            var process = MongoNodes.process(node, "big");
            throw new AssertionError("30 s later the process is " + process.getStatus() + ", more "
                    + MongoNodes.step(node, "big", "more").getStatus() + ", unbook " + MongoNodes.step(node, "big", "unbook").getStatus()
                    + ", unbook ran " + MongoNodes.worker(node).invocationsOf("unbook") + " times; its log: "
                    + node.getBean(LogMessageRepository.class).findByProcessId(process.id()).stream().map(m -> m.getMessage()).toList());
        }
    }

}
