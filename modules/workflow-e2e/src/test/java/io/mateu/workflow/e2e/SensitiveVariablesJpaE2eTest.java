package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static io.mateu.workflow.e2e.support.TestWorker.var;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sensitive variables on the durable path (embedded + JPA on H2): the worker still gets plaintext and the
 * process still completes through the outbox, while no table — process, step, outbox, log — holds the card
 * number or the authorization code in clear. Read raw, with SQL, as an attacker with the database would.
 */
class SensitiveVariablesJpaE2eTest extends AbstractJpaE2eTest {

    static io.mateu.workflow.dtos.Variable dto(String name, String value) {
        return new io.mateu.workflow.dtos.Variable(name, value);
    }

    static final String CARD = "4111111111111111";

    @Autowired JdbcTemplate jdbc;

    @Test
    void nothingAtRestHoldsTheSensitiveValuesInClear() {
        worker.on("charge", TestWorker.succeed(var("authCode", "AUTH-7731")));
        worker.on("visa", (request, callback, n) -> callback.fail("could not book card " + CARD));

        createProcess("sensitive-payment", "jpa-pay-1", dto("cardNumber", CARD), dto("amount", "120"));
        awaitStatus("jpa-pay-1", ProcessStatus.ERROR);

        // The worker, in process, got plaintext; the guard read it.
        assertThat(worker.received().getFirst().variables()).contains(dto("cardNumber", CARD));
        assertThat(worker.invocationsOf("visa")).isEqualTo(1);
        // The repositories give the engine plaintext back.
        assertThat(process("jpa-pay-1").getVariables())
                .contains(new io.mateu.workflow.domain.aggregates.Variable("cardNumber", CARD),
                        new io.mateu.workflow.domain.aggregates.Variable("authCode", "AUTH-7731"));

        var processRow = jdbc.queryForObject("select variables from process_entity where business_key = 'jpa-pay-1'", String.class);
        assertThat(processRow).contains("ec:enc:v1:e2e-test:").contains("\"amount\"").contains("120")
                .doesNotContain(CARD).doesNotContain("AUTH-7731");
        assertThat(jdbc.queryForList("select variables from step_execution_entity", String.class))
                .isNotEmpty().allSatisfy(row -> assertThat(String.valueOf(row)).doesNotContain(CARD).doesNotContain("AUTH-7731"));
        assertThat(jdbc.queryForList("select payload from outbox_message_entity", String.class))
                .isNotEmpty().allSatisfy(row -> assertThat(row).doesNotContain(CARD).doesNotContain("AUTH-7731"))
                .anySatisfy(row -> assertThat(row).contains("ec:enc:v1:"));
        assertThat(jdbc.queryForList("select message from log_message_entity", String.class))
                .allSatisfy(row -> assertThat(String.valueOf(row)).doesNotContain(CARD))
                .anySatisfy(row -> assertThat(String.valueOf(row)).contains("could not book card ••••"));
    }

    /**
     * Sealing goes by variable name, and a forEach hands each item of the list to its iteration under another
     * one ({@code as}): the items of a sensitive list were written in clear with every iteration, and its label.
     */
    @Test
    void theItemsOfASensitiveListAreSealedInTheirIterationsToo() {
        worker.on("charge-each", TestWorker.succeed());

        createProcess("sensitive-foreach", "jpa-cards-1", dto("cards", "[\"" + CARD + "\", \"4000000000000002\"]"));
        org.awaitility.Awaitility.await().atMost(TIMEOUT).untilAsserted(() -> assertThat(worker.invocationsOf("charge-each")).isEqualTo(2));
        org.awaitility.Awaitility.await().atMost(TIMEOUT).untilAsserted(() -> assertThat(step("jpa-cards-1", "hold").getStatus())
                .isNotEqualTo(io.mateu.workflow.domain.aggregates.StepExecutionStatus.CREATED));

        // The worker, in process, got each card in clear.
        assertThat(worker.received().stream().flatMap(task -> task.variables().stream())
                .filter(variable -> "card".equals(variable.name())).map(io.mateu.workflow.dtos.Variable::value))
                .containsExactlyInAnyOrder(CARD, "4000000000000002");
        // Its label, made from the card, is masked for whoever sees the iteration.
        assertThat(steps("jpa-cards-1").stream().filter(run -> run.getItemLabel() != null)
                .map(io.mateu.workflow.domain.aggregates.StepExecution::getItemLabel)).hasSize(2).containsOnly("••••");
        for (var table : java.util.List.of("step_execution_entity", "process_entity", "outbox_message_entity", "log_message_entity")) {
            assertThat(jdbc.queryForList("select * from " + table)).as(table)
                    .allSatisfy(row -> assertThat(String.valueOf(row)).doesNotContain(CARD).doesNotContain("4000000000000002"));
        }
    }

    @Autowired io.mateu.workflow.application.services.ProcessOperationsService operations;

    private void startSensitive(String definitionId, String businessKey) {
        operations.start(definitionId, businessKey, java.util.List.of(
                new io.mateu.workflow.domain.aggregates.Variable("customerId", "C-1"),
                new io.mateu.workflow.domain.aggregates.Variable("cardNumber", CARD)),
                new io.mateu.workflow.security.AuthorizationContext("ann", java.util.List.of(), java.util.List.of()), null);
    }

    private String waitingStart() {
        return jdbc.queryForObject("select request_json from flow_control_pending", String.class);
    }

    @Test
    void aStartThatWaitsForItsDebounceIsSealed() {
        worker.on("pay", TestWorker.succeed());
        startSensitive("sensitive-debounced", "wait-1");
        assertThat(waitingStart()).contains("ec:enc:v1:e2e-test:").contains("C-1").doesNotContain(CARD);

        awaitStatus("wait-1", ProcessStatus.COMPLETED);
        assertThat(worker.received().getFirst().variables()).contains(dto("cardNumber", CARD));
    }

    @Test
    void aStartThatWaitsInTheThrottlesQueueIsSealed() {
        worker.on("pay", TestWorker.succeed());
        startSensitive("sensitive-throttled", "queue-1");
        startSensitive("sensitive-throttled", "queue-2");
        assertThat(waitingStart()).contains("ec:enc:v1:e2e-test:").doesNotContain(CARD);

        awaitStatus("queue-2", ProcessStatus.COMPLETED);
        assertThat(worker.received().getLast().variables()).contains(dto("cardNumber", CARD));
    }

    /** As every version before kept it. */
    @Test
    void aWaitingStartStoredInClearIsStillStarted() {
        worker.on("pay", TestWorker.succeed());
        startSensitive("sensitive-debounced", "clear-1");
        var clear = waitingStart().replaceAll("ec:enc:v1:[^\"]+", CARD);
        assertThat(jdbc.update("update flow_control_pending set request_json = ?", clear)).isEqualTo(1);

        awaitStatus("clear-1", ProcessStatus.COMPLETED);
        assertThat(worker.received().getFirst().variables()).contains(dto("cardNumber", CARD));
    }

    /** A worker's error names the field it failed on, and not the JSON it came in: that is masked too. */
    @Test
    void anErrorThatQuotesAPartOfASensitiveValueIsStoredMasked() {
        worker.on("charge", (request, callback, n) -> callback.fail("card " + CARD + " refused for this patient"));
        createProcess("sensitive-payment", "jpa-part-1", dto("cardNumber", "none"),
                dto("patient.record", "{\"cards\":[\"" + CARD + "\"],\"active\":true}"));
        awaitStatus("jpa-part-1", ProcessStatus.ERROR);

        for (var table : java.util.List.of("step_execution_entity", "process_entity", "outbox_message_entity", "log_message_entity")) {
            assertThat(jdbc.queryForList("select * from " + table)).as(table)
                    .allSatisfy(row -> assertThat(String.valueOf(row)).doesNotContain(CARD));
        }
        assertThat(jdbc.queryForList("select message from log_message_entity", String.class))
                .anySatisfy(line -> assertThat(String.valueOf(line)).contains("card •••• refused for this patient"));
    }
}
