package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.List;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** What MongoDB holds: a sensitive variable is never there in clear, and variables that do not fit fail their step. */
class MongoStoredVariablesTest {

    static final String CARD = "4111111111111111";
    static final AuthorizationContext ANN = new AuthorizationContext("ann", List.of(), List.of());
    String database;
    ConfigurableApplicationContext node;

    @BeforeEach
    void up() {
        database = MongoNodes.freshDatabase();
        node = MongoNodes.node("alive", database, null);
    }

    @AfterEach
    void down() {
        node.close();
        MongoNodes.database(database).drop();
    }

    private TreeSet<String> collectionsWithTheCardInClear() {
        var found = new TreeSet<String>();
        var db = MongoNodes.database(database);
        for (var name : db.listCollectionNames()) {
            for (var document : db.getCollection(name).find()) {
                if (document.toJson().contains(CARD)) {
                    found.add(name);
                }
            }
        }
        return found;
    }

    @Test
    void controlAStartedProcess() {
        MongoNodes.worker(node).on("charge", TestWorker.deferForever());
        MongoNodes.start(node, "sensitive-payment", "card-0", new io.mateu.workflow.dtos.Variable("cardNumber", CARD));
        assertThat(collectionsWithTheCardInClear()).isEmpty();
    }

    @Test
    void controlAKeptMessage() {
        node.getBean(ProcessUpstreamEventUseCase.class).handle(new ProcessUpstreamEventCommand(new MessageReceived(
                "card-given", "card-1", List.of(new io.mateu.workflow.dtos.Variable("cardNumber", CARD)))));
        assertThat(MongoNodes.database(database).getCollection("ec_buffered_message").countDocuments()).isEqualTo(1);
        assertThat(collectionsWithTheCardInClear()).isEmpty();
    }

    @Test
    void aStartThatWaitsForItsDebounce() {
        node.getBean(ProcessOperationsService.class).start("sensitive-debounced", null,
                List.of(new Variable("customerId", "C-1"), new Variable("cardNumber", CARD)), ANN, null);
        assertThat(MongoNodes.database(database).getCollection("ec_flow_pending").countDocuments()).isEqualTo(1);
        assertThat(collectionsWithTheCardInClear()).isEmpty();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(MongoNodes.worker(node).received()).singleElement()
                .satisfies(task -> assertThat(task.variables()).as("read back opened")
                        .contains(new io.mateu.workflow.dtos.Variable("cardNumber", CARD))));
    }

    /** Two steps that each leave {@code megabytes} values of a million characters: each within the input limits (8 MiB). */
    private void twoStepsLeaving(int megabytes) {
        var worker = MongoNodes.worker(node);
        for (var stepId : List.of("s1", "s2")) {
            worker.on(stepId, TestWorker.succeed(java.util.stream.IntStream.range(0, megabytes)
                    .mapToObj(i -> TestWorker.var(stepId + "_" + i, "x".repeat(1_000_000)))
                    .toArray(io.mateu.workflow.domain.aggregates.Variable[]::new)));
        }
        MongoNodes.start(node, "sequential-3", "big");
    }

    private String log() {
        return String.join("\n", node.getBean(io.mateu.workflow.application.out.LogMessageRepository.class)
                .findByProcessId(MongoNodes.process(node, "big").id()).stream().map(m -> m.getMessage()).toList());
    }

    @Test
    void variablesOfFourMegabytesFit() {
        twoStepsLeaving(2);
        assertThat(MongoNodes.process(node, "big").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
    }

    /** The third step would be stored with all of them, twice: in it and in the task it sends. */
    @Test
    void aStepWhoseVariablesDoNotFitFailsAndSaysSo() {
        twoStepsLeaving(6);
        assertThat(MongoNodes.process(node, "big").getStatus()).isEqualTo(ProcessStatus.ERROR);
        assertThat(MongoNodes.step(node, "big", "s2").getStatus()).isEqualTo(StepExecutionStatus.COMPLETED);
        assertThat(MongoNodes.step(node, "big", "s3").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(log()).contains("VARIABLES_TOO_LARGE");
    }

    /** The process itself does not fit with what the step returned: the step that returned it is the one that fails. */
    @Test
    void aStepWhoseReplyDoesNotFitInTheProcessFailsAndSaysSo() {
        twoStepsLeaving(17);
        assertThat(MongoNodes.process(node, "big").getStatus()).isEqualTo(ProcessStatus.ERROR);
        assertThat(MongoNodes.step(node, "big", "s1").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(log()).contains("VARIABLES_TOO_LARGE");
    }

    /** Three iterations of 7 MB: each fits, and what the engine collects from them does not. */
    @Test
    void aForEachWhoseCollectedResultsDoNotFitFailsAndSaysSo() throws Exception {
        io.mateu.workflow.e2e.support.Definitions.deploy(node.getBean(io.mateu.workflow.application.out.WorkflowDefinitionRepository.class), """
                id: big-each
                name: Documents of each room
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: doc, type: ACTION, name: d, topic: w, preconditionStepId: start, forEach: {items: rooms, mode: sequential, output: docs}}
                  - {id: end, type: END, name: e, preconditionStepId: doc}
                """);
        MongoNodes.worker(node).on("doc", TestWorker.succeed(java.util.stream.IntStream.range(0, 7)
                .mapToObj(i -> TestWorker.var("doc" + i, "x".repeat(1_000_000)))
                .toArray(io.mateu.workflow.domain.aggregates.Variable[]::new)));
        MongoNodes.start(node, "big-each", "big", new io.mateu.workflow.dtos.Variable("rooms", "[1,2,3]"));

        await().atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(MongoNodes.process(node, "big").getStatus()).isEqualTo(ProcessStatus.ERROR));
        assertThat(log()).contains("VARIABLES_TOO_LARGE");
    }
}
