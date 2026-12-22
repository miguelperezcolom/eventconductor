package com.example.series;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/** Season 2, deep dive 5 — FORK and JOIN (room-for-arrival): the AND join waits for all three branches. */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesForkJoinTest {

    @Test
    void theRoomIsReadyOnlyWhenAllThreeBranchesAreDone(WorkflowTestRuntime runtime) {
        runtime.whenStep("fill-minibar").thenComplete(Map.of("minibar", "stocked"));
        runtime.whenStep("place-welcome-pack").thenComplete(Map.of("welcomePack", "Welcome, Alba Ruiz"));
        var p = runtime.start("room-for-arrival", "ARRIVAL-T1", Map.of("guest", "Alba Ruiz", "room", "214"));

        assertThat(p).hasPassedSteps("get-ready", "fill-minibar", "place-welcome-pack").hasNotPassedSteps("all-done", "room-ready");

        runtime.sendMessage("room-clean", "214");
        assertThat(p).isCompleted().hasPassedSteps("wait-clean", "all-done", "room-ready")
                .hasVariable("minibar", "stocked").hasVariable("welcomePack", "Welcome, Alba Ruiz");
    }
}
