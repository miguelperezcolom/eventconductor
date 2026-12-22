package com.example.series;

import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.humantasks.HumanTaskAssignment;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Season 2, "EventConductor deep dives" — deep dive 6, USER_TASK: goodwill-gesture. Offered to the front-desk
 * managers with a priority from the amount; reassigned to the duty managers when nobody takes it; handed to the
 * general manager (escalateTo) when it is still open much later.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesUserTaskTest {

    private static final Map<String, Object> ALBA = Map.of("guest", "Alba Ruiz", "complaint", "Room 214: no hot water",
            "gesture", "Dinner for two", "amount", 120);

    @Test
    void aManagerApprovesAndTheGuestIsTold(WorkflowTestRuntime runtime) {
        runtime.whenStep("approve").thenComplete(Map.of("gesture", "Dinner for two", "amount", "120", "approved", "true"));
        runtime.whenStep("tell-guest").thenComplete(Map.of("toldGuest", "Alba Ruiz: Dinner for two, with our apologies"));
        var p = runtime.start("goodwill-gesture", "GOOD-T1", ALBA);
        var assignment = HumanTaskAssignment.fromJson(
                runtime.invocationsOf("approve").getFirst().variable(HumanTaskAssignment.VARIABLE));
        assertThat(assignment.candidateGroups()).containsExactly("front-desk-managers");
        assertThat(assignment.priority()).isEqualTo(80);
        assertThat(p).isCompleted().hasPassedSteps("approve", "decided", "tell-guest", "done")
                .hasNotPassedSteps("gm-review")
                .hasVariable("toldGuest", "Alba Ruiz: Dinner for two, with our apologies");
    }

    @Test
    void nobodyTakesItSoItIsReassignedAndThenTheGeneralManagerDecides(WorkflowTestRuntime runtime) {
        var p = runtime.start("goodwill-gesture", "GOOD-T2", Map.of("guest", "Bruno Costa", "complaint", "Noisy room",
                "gesture", "A bottle of wine", "amount", 40));
        assertThat(HumanTaskAssignment.fromJson(runtime.invocationsOf("approve").getFirst()
                .variable(HumanTaskAssignment.VARIABLE)).priority()).isEqualTo(40);

        runtime.advanceTime(Duration.ofMinutes(11));
        var approve = p.stepExecutions("approve").getFirst();
        assertThat(approve.escalationsFired()).isEqualTo(1);
        assertThat(approve.assignment().candidateGroups()).containsExactly("duty-managers");

        runtime.whenStep("tell-guest").thenComplete(Map.of("toldGuest", "Bruno Costa: A bottle of wine, with our apologies"));
        runtime.whenStep("gm-review").thenComplete(Map.of("gesture", "A bottle of wine", "amount", "40", "approved", "true"));
        runtime.advanceTime(Duration.ofHours(2));
        assertThat(p).hasStepStatus("approve", StepExecutionStatus.TIMEOUT).isCompleted()
                .hasPassedSteps("gm-review", "decided", "tell-guest", "done");
    }
}
