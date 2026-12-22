package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.ProcessUpdateRepository;
import io.mateu.workflow.application.updates.ProcessUpdateService;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.ForEachReplanScenario;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** An update's replan on a keyed forEach in memory mode (and on MongoDB with -De2e.persistence=mongo): see {@link ForEachReplanScenario}. */
class ForEachReplanE2eTest extends AbstractE2eTest {

    @Autowired ProcessUpdateService service;
    @Autowired ProcessUpdateRepository updates;

    ForEachReplanScenario scenario;

    @BeforeEach
    void scenario() {
        scenario = new ForEachReplanScenario(service, processUpstreamEventUseCase, processRepository,
                stepExecutionRepository, updates, worker);
    }

    @Test
    void aReplanKeepsMovesRemovesAndAdds() throws Exception {
        scenario.aReplanKeepsMovesRemovesAndAdds();
    }

    @Test
    void aReplannedStepCompletesWithTheItemsItHasNow() throws Exception {
        scenario.aReplannedStepCompletesWithTheItemsItHasNow();
    }

    @Test
    void aReplanThatCannotTellItemsApartFailsTheUpdate() throws Exception {
        scenario.aReplanThatCannotTellItemsApartFailsTheUpdate();
    }
}
