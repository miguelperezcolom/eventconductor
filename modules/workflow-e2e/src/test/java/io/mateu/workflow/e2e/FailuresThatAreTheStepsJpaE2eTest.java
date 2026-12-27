package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** What fails a step, a child or a start is told where it belongs, and holds nothing else back. */
class FailuresThatAreTheStepsJpaE2eTest extends AbstractJpaE2eTest {

    static final AuthorizationContext ANN = new AuthorizationContext("ann", List.of(), List.of());

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ProcessOperationsService operations;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    private void family() {
        Definitions.deploy(definitions, """
                id: own-child
                name: child
                version: 1
                processLock: {name: booking, key: k}
                steps:
                  - {id: start, type: START, name: s}
                  - {id: end, type: END, name: e, preconditionStepId: start}
                """);
        Definitions.deploy(definitions, """
                id: own-parent
                name: parent
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: child, type: PROCESS, name: c, childWorkflowDefinitionId: own-child, preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: child}
                """);
    }

    @Test
    void controlAChildWithAShortProcessLockKey() {
        family();
        createProcess("own-parent", "parent-ok", new io.mateu.workflow.dtos.Variable("k", "x"));
        awaitStatus("parent-ok", ProcessStatus.COMPLETED);
    }

    /** The child fails on its processLock key; its parent must hear of it. */
    @Test
    void theParentOfAChildWhoseProcessLockKeyIsTooLongIsTold() {
        family();
        createProcess("own-parent", "parent-long", new io.mateu.workflow.dtos.Variable("k", "x".repeat(256)));
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(processRepository.findAll())
                .anyMatch(p -> "own-child".equals(p.getWorkflowDefinitionId()) && p.getStatus() == ProcessStatus.ERROR));
        var child = processRepository.findAll().stream().filter(p -> "own-child".equals(p.getWorkflowDefinitionId())).findFirst().orElseThrow();
        assertThat(child.getFinished()).isNotNull();
        awaitStatus("parent-long", ProcessStatus.ERROR);
    }

    /** A worker with a bug: it writes inside its own read-only transaction. That is its failure, not an outage. */
    @Test
    void aWorkerThatWritesInAReadOnlyTransactionFailsItsStep() {
        var postgres = "postgres".equals(System.getProperty("e2e.database"));
        if (postgres) {
            jdbc.execute("create table bookings (id int)");
        }
        worker.on("s1", (request, callback, n) -> {
            if (postgres) {
                var readOnly = new TransactionTemplate(transactions);
                readOnly.setReadOnly(true);
                readOnly.executeWithoutResult(s -> jdbc.update("insert into bookings values (1)"));
            } else {
                throw new IllegalStateException("could not book", new java.sql.SQLException(
                        "ERROR: cannot execute INSERT in a read-only transaction", "25006"));
            }
            callback.complete();
        });
        createProcess("sequential-3", "read-only-bug");
        try {
            awaitStatus("read-only-bug", ProcessStatus.ERROR);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError(process("read-only-bug").getStatus() + " after 15 s, the worker ran "
                    + worker.invocationsOf("s1") + " times");
        }
    }

    /** One waiting start that cannot be read lets the ones behind it go. */
    @Test
    void aWaitingStartThatCannotBeReadDoesNotHoldBackTheOthers() {
        Definitions.deploy(definitions, """
                id: own-throttled
                name: throttled
                version: 1
                startPolicy: { throttle: { limit: 1, period: PT1S } }
                steps:
                  - {id: start, type: START, name: s}
                  - {id: end, type: END, name: e, preconditionStepId: start}
                """);
        operations.start("own-throttled", "t-1", List.of(new Variable("note", "a")), ANN, null);
        operations.start("own-throttled", "t-2", List.of(new Variable("note", "waiting")), ANN, null);
        assertThat(jdbc.update("UPDATE flow_control_pending SET request_json = REPLACE(request_json, 'waiting', ?)",
                sealedWithAKeyThatIsMissing())).isOne();
        operations.start("own-throttled", "t-3", List.of(new Variable("note", "c")), ANN, null);
        awaitStatus("t-1", ProcessStatus.COMPLETED);
        try {
            awaitStatus("t-3", ProcessStatus.COMPLETED);
        } catch (org.awaitility.core.ConditionTimeoutException e) {
            throw new AssertionError("t-3 never started; waiting: "
                    + jdbc.queryForObject("select count(*) from flow_control_pending", Integer.class));
        }
    }

    /** What a node with another key sealed: this one does not have it. */
    static String sealedWithAKeyThatIsMissing() {
        return new io.mateu.workflow.crypto.VariableEncryption(new io.mateu.workflow.crypto.AesGcmVariableCodec(
                "former", java.util.Map.of("former", new byte[32]))).seal("a card");
    }
}
