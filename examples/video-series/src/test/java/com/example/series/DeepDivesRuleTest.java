package com.example.series;

import com.example.series.workers.RuleHandlers;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestApplication;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Season 2, deep dive 13 — RULE (room-upgrade): the real decision table (rules/room-upgrade.yaml) decides, through
 * the app's own evaluate-rule handler, and its outputs become process variables. Only the upgrade offer is mocked.
 */
@EventConductorTest(classes = {WorkflowTestApplication.class, RuleHandlers.class}, properties = SeriesTests.NO_CRON)
class DeepDivesRuleTest {

    @Test
    void aGoldGuestIsOfferedTheSuite(WorkflowTestRuntime runtime) {
        runtime.whenStep("offer-upgrade").thenComplete(Map.of("offeredTo", "Alba Ruiz"));
        var p = runtime.start("room-upgrade", "UPG-T1", Map.of("guest", "Alba Ruiz", "tier", "gold", "nights", 2, "occupancy", 72));
        assertThat(p).isCompleted().hasPassedSteps("check-upgrade", "upgrade-or-not", "offer-upgrade", "offered")
                .hasNotPassedSteps("as-booked").hasVariable("upgradeTo", "suite").hasVariable("price", "0");
    }

    @Test
    void aLongSilverStayIsOfferedASeaViewForAFee(WorkflowTestRuntime runtime) {
        runtime.whenStep("offer-upgrade").thenComplete(Map.of("offeredTo", "Tom Weber"));
        var p = runtime.start("room-upgrade", "UPG-T2", Map.of("guest", "Tom Weber", "tier", "silver", "nights", 4, "occupancy", 72));
        assertThat(p).isCompleted().hasPassedSteps("offer-upgrade", "offered")
                .hasVariable("upgradeTo", "sea view").hasVariable("price", "25");
    }

    @Test
    void aFullHotelKeepsTheRoomAsBooked(WorkflowTestRuntime runtime) {
        var p = runtime.start("room-upgrade", "UPG-T3", Map.of("guest", "Lena Fischer", "tier", "gold", "nights", 3, "occupancy", 94));
        assertThat(p).isCompleted().hasPassedSteps("check-upgrade", "upgrade-or-not", "as-booked")
                .hasNotPassedSteps("offer-upgrade").hasVariable("upgradeTo", "none");
    }
}
