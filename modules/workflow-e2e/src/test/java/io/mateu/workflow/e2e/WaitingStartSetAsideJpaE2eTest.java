package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.sync.SyncInvocationService;
import io.mateu.workflow.application.sync.SyncReplyWaiters;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.SyncInvocationHttp;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Starts that wait in a throttle queue, and the synchronous ones of the same key. */
class WaitingStartSetAsideJpaE2eTest extends AbstractJpaE2eTest {

    static final AuthorizationContext ANN = new AuthorizationContext("ann", List.of(), List.of());
    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ProcessOperationsService operations;
    @Autowired SyncInvocationService sync;
    @Autowired SyncReplyWaiters waiters;
    @Autowired WorkflowMetrics metrics;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Autowired io.mateu.workflow.application.services.VariableProtection protection;

    /** What a node with another key sealed: this one does not have it. */
    static String sealedWithAKeyThatIsMissing() {
        return new io.mateu.workflow.crypto.VariableEncryption(new io.mateu.workflow.crypto.AesGcmVariableCodec(
                "former", java.util.Map.of("former", new byte[32]))).seal("a card");
    }

    /** What an earlier version let in: a text that only looks sealed, sealed as the text it is. */
    private String aTextThatOnlyLooksSealed() {
        return protection.sealDtos(List.of(new io.mateu.workflow.dtos.Variable("note", "ec:enc:v1:nokey:AAAA")),
                protection.policies().ofDefinitionId("one-a-second")).getFirst().value();
    }

    /** @param stored the value the start waits with, instead of the one it came with; null to leave it */
    private void run(String stored) throws Exception {
        Definitions.deploy(definitions, """
                id: one-a-second
                name: throttled
                version: 1
                syncInvocation: { enabled: true }
                startPolicy: { throttle: { limit: 1, period: PT1S } }
                steps:
                  - {id: start, type: START, name: s}
                  - {id: reply, type: REPLY, name: r, replyVariables: [note], preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: reply}
                """);
        operations.start("one-a-second", "t-1", List.of(new Variable("note", "a")), ANN, null);
        int waiting = 0;
        // One that comes when the second is over does not wait: on a slow database, the next one does.
        for (int i = 2; i < 12 && waiting == 0; i++) {
            operations.start("one-a-second", "t-" + i, List.of(new Variable("note", "waiting")), ANN, null);
            waiting = stored == null ? 1
                    : jdbc.update("UPDATE flow_control_pending SET request_json = REPLACE(request_json, 'waiting', ?)", stored);
        }
        assertThat(waiting).isOne();
        awaitStatus("t-1", ProcessStatus.COMPLETED);
        Thread.sleep(6000); // six windows with room
        var http = new SyncInvocationHttp(sync, waiters, metrics);
        var statuses = new java.util.ArrayList<Integer>();
        for (int i = 0; i < 4; i++) {
            statuses.add(http.invoke("one-a-second", "s-" + i, null, "{\"businessKey\": \"s-" + i + "\"}").getResponse().getStatus());
            Thread.sleep(1500);
        }
        assertThat(statuses).as("one synchronous start every 1.5 s, one a second allowed").containsOnly(200);
        if (stored != null) {
            assertThat(jdbc.queryForList("SELECT kind FROM flow_control_pending", String.class)).as("it is not lost")
                    .containsExactly("THROTTLE_ASIDE");
        }
    }

    @Test
    void theWaitingStartIsReadable() throws Exception {
        run(null);
    }

    @Test
    void theWaitingStartIsNotReadable() throws Exception {
        run(sealedWithAKeyThatIsMissing());
    }

    @Test
    void theWaitingStartIsOneNoProcessIsCreatedWith() throws Exception {
        run(aTextThatOnlyLooksSealed());
    }

    /** Refused to whoever asks for it, also when it would have had to wait: nothing is left in the queue. */
    @Test
    void aValueThatOnlyLooksSealedDoesNotGetToWait() throws Exception {
        Definitions.deploy(definitions, """
                id: one-an-hour
                name: throttled
                version: 1
                syncInvocation: { enabled: true }
                startPolicy: { throttle: { limit: 1, period: PT1H } }
                steps:
                  - {id: start, type: START, name: s}
                  - {id: reply, type: REPLY, name: r, replyVariables: [note], preconditionStepId: start}
                  - {id: end, type: END, name: e, preconditionStepId: reply}
                """);
        operations.start("one-an-hour", "h-1", List.of(new Variable("note", "a")), ANN, null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> operations.start("one-an-hour", "h-2",
                List.of(new Variable("note", "ec:enc:v1:nokey:AAAA")), ANN, null))
                .isInstanceOf(io.mateu.workflow.input.InputLimits.InputRejectedException.class).hasMessageContaining("note");
        assertThat(new SyncInvocationHttp(sync, waiters, metrics).invoke("one-an-hour", "s-h", null,
                "{\"businessKey\": \"h-3\", \"variables\": {\"note\": \"ec:enc:v1:nokey:AAAA\"}}").getResponse().getStatus()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flow_control_pending", Integer.class)).isZero();
    }
}
