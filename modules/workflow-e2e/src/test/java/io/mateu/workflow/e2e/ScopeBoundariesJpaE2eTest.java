package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ScopeBoundariesE2eTest} through the database: the watchers, the failure code and what a boundary
 * did (V64) survive separate reads, and the deadline still interrupts and rolls back the scope.
 */
class ScopeBoundariesJpaE2eTest extends AbstractJpaE2eTest {

    @Test
    void theDeadlineInterruptsTheScopeThroughTheDatabase() {
        worker.on("bloquear", TestWorker.succeed());
        worker.on("liberar", TestWorker.succeed());
        worker.on("confirmar", TestWorker.deferForever());
        worker.on("recordar", TestWorker.succeed());
        worker.on("avisar", TestWorker.succeed());

        createProcess("scope-deadline", "sc-jpa-1");

        awaitStatus("sc-jpa-1", ProcessStatus.COMPLETED);
        var scope = step("sc-jpa-1", "reservar");
        assertThat(scope.getStatus()).isEqualTo(StepExecutionStatus.CANCELLED);
        assertThat(scope.getBoundaryOutcome()).isEqualTo("interrupted:plazo");
        assertThat(steps("sc-jpa-1")).filteredOn(s -> "reservar~recordatorio".equals(s.getStepId()))
                .anyMatch(s -> "fired".equals(s.getBoundaryOutcome()));
        assertThat(worker.invocationsOf("avisar")).isEqualTo(1);
        assertThat(worker.invocationsOf("confirmada")).isZero();
    }

    @Test
    void aCaughtErrorKeepsItsCodeThroughTheDatabase() {
        worker.on("bloquear", TestWorker.succeed());
        worker.on("liberar", TestWorker.succeed());
        worker.on("confirmar", TestWorker.failWith("[non-retryable] SIN_DISPONIBILIDAD: full"));
        worker.on("alternativas", TestWorker.succeed());

        createProcess("scope-cancel-error", "sc-jpa-2");

        awaitStatus("sc-jpa-2", ProcessStatus.COMPLETED);
        var scope = step("sc-jpa-2", "reservar");
        assertThat(scope.getFailureCode()).isEqualTo("SIN_DISPONIBILIDAD");
        assertThat(scope.getBoundaryOutcome()).isEqualTo("caught:sin-hab");
        assertThat(worker.invocationsOf("alternativas")).isEqualTo(1);
    }
}
