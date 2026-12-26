package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A lock or correlation key computed from the process's data may come out empty, or longer than its column. The first
 * is a key like any other on every database (Oracle stores it as NULL); the second fails its step, with the reason.
 * Both left the process RUNNING for good, with nothing on it to say why.
 */
class KeyLimitsJpaE2eTest extends AbstractJpaE2eTest {

    private static final String LOCK = """
            id: key-lock
            name: lock
            version: 1
            steps:
              - {id: start, type: START, name: s}
              - {id: lock, type: LOCK, name: l, lockName: booking, lockKey: k, preconditionStepId: start}
              - {id: unlock, type: UNLOCK, name: u, lockName: booking, lockKey: k, preconditionStepId: lock}
              - {id: end, type: END, name: e, preconditionStepId: unlock}
            """;
    private static final String WAIT = """
            id: key-wait
            name: wait
            version: 1
            steps:
              - {id: start, type: START, name: s}
              - {id: wait, type: WAIT_FOR_MESSAGE, name: w, messageName: paid, correlationExpression: k, preconditionStepId: start}
              - {id: end, type: END, name: e, preconditionStepId: wait}
            """;
    private static final String SERIALIZED = """
            id: key-serialized
            name: serialized
            version: 1
            processLock: {name: booking, key: k}
            steps:
              - {id: start, type: START, name: s}
              - {id: end, type: END, name: e, preconditionStepId: start}
            """;
    private static final String MOVED = """
            id: key-moved
            name: moved
            version: 1
            steps:
              - {id: start, type: START, name: s}
              - {id: wait, type: WAIT_FOR_MESSAGE, name: w, messageName: paid, correlationExpression: k, preconditionStepId: start}
              - {id: rename, type: ACTION, name: r, preconditionStepId: start}
              - {id: end, type: END, name: e, preconditionStepId: wait}
            """;

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired LogMessageRepository logs;

    @BeforeEach
    void deploy() {
        List.of(LOCK, WAIT, SERIALIZED, MOVED).forEach(yaml -> Definitions.deploy(definitions, yaml));
    }

    private void message(String key) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(new MessageReceived("paid", key, List.of())));
    }

    private void locks(String businessKey, String key) {
        createProcess("key-lock", businessKey, new Variable("k", key));
        awaitStatus(businessKey, ProcessStatus.COMPLETED);
    }

    private void waits(String businessKey, String key) {
        createProcess("key-wait", businessKey, new Variable("k", key));
        await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(step(businessKey, "wait").getStatus()).isEqualTo(StepExecutionStatus.PENDING));
        assertThat(step(businessKey, "wait").getAwaitingCorrelationKey()).isEqualTo(key);
        message(key);
        awaitStatus(businessKey, ProcessStatus.COMPLETED);
    }

    private void failsOverTheLimit(String definition, String businessKey) {
        createProcess(definition, businessKey, new Variable("k", "x".repeat(256)));
        awaitStatus(businessKey, ProcessStatus.ERROR);
        saysTheKeyIsTooLong(businessKey);
    }

    private void saysTheKeyIsTooLong(String businessKey) {
        await().atMost(TIMEOUT).untilAsserted(() -> assertThat(logs.findByProcessId(process(businessKey).getId()))
                .anySatisfy(line -> {
                    assertThat(line.getMessageType()).isEqualTo("Error");
                    assertThat(line.getMessage()).contains("256 characters long, over the 255 character limit");
                }));
    }

    @Test
    void anEmptyLockKeyIsAKey() {
        locks("lock-empty", "");
    }

    @Test
    void anEmptyCorrelationKeyIsAKey() {
        waits("wait-empty", "");
    }

    @Test
    void theLongestKeysFit() {
        locks("lock-255", "x".repeat(255));
        waits("wait-255", "x".repeat(255));
        locks("lock-emoji", "\uD83D\uDE00".repeat(120));
    }

    @Test
    void aLockKeyOverTheLimitFailsItsStep() {
        failsOverTheLimit("key-lock", "lock-256");
        assertThat(step("lock-256", "lock").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
    }

    @Test
    void aCorrelationKeyOverTheLimitFailsItsStep() {
        failsOverTheLimit("key-wait", "wait-256");
        assertThat(step("wait-256", "wait").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
    }

    @Test
    void aProcessLockKeyOverTheLimitFailsTheProcess() {
        failsOverTheLimit("key-serialized", "serialized-256");
    }

    /** The key follows the process's data while the step waits, and can outgrow the limit then too. */
    @Test
    void aWaitWhoseKeyOutgrowsTheLimitFails() {
        worker.on("rename", (request, callback, invocation) -> callback.complete(List.of(
                new io.mateu.workflow.domain.aggregates.Variable("k", "x".repeat(256)))));
        createProcess("key-moved", "moved-256", new Variable("k", "short"));
        awaitStatus("moved-256", ProcessStatus.ERROR);
        saysTheKeyIsTooLong("moved-256");
        assertThat(step("moved-256", "wait").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
    }
}
