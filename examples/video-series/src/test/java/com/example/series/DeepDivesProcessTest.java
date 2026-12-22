package com.example.series;

import com.example.series.workers.GroupCheckinHandlers;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import io.mateu.workflow.worker.api.TaskFailure;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Season 2, deep dive 17 — PROCESS (group-checkin, one room-checkin child per room): the keys come back in room order
 * and nothing else does; a room that fails for good fails the step.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesProcessTest {

    private static Map<String, Object> group(String... rooms) {
        return Map.of("cardToken", "tok-9", "rooms",
                List.of(rooms).stream().map(n -> Map.of("number", n, "guest", "Guest of " + n)).toList());
    }

    @Test
    void theWorkersAreDeterministic() throws Exception {
        var handlers = new GroupCheckinHandlers();
        org.assertj.core.api.Assertions.assertThat(
                handlers.cutKey().handler().handle(Map.of("number", "201"), null).keyId()).isEqualTo("KEY-201");
        org.assertj.core.api.Assertions.assertThat(
                handlers.registerOccupant().handler().handle(Map.of("number", "201"), null).registration()).isEqualTo("REG-201");
        assertThatThrownBy(() -> handlers.registerOccupant().handler().handle(Map.of("number", "999"), null))
                .isInstanceOf(TaskFailure.class).hasMessageContaining("no room 999");
    }

    @Test
    void everyRoomIsAChildAndOnlyItsKeyComesBack(WorkflowTestRuntime runtime) {
        runtime.whenStep("register-occupant").thenComplete(Map.of("registration", "REG"));
        runtime.whenStep("cut-key").thenComplete(Map.of("keyId", "KEY"));
        runtime.whenStep("welcome-group").thenComplete(Map.of("welcomed", "yes"));

        var process = runtime.start("group-checkin", "ROOMS-T1", group("201", "202"));

        assertThat(process).isCompleted().hasPassedSteps("check-in-rooms", "welcome-group", "done")
                .hasVariable("keys", "[\"KEY\",\"KEY\"]");
        org.assertj.core.api.Assertions.assertThat(process.variables()).doesNotContainKey("registration");
    }

    @Test
    void aRoomThatFailsForGoodFailsTheStep(WorkflowTestRuntime runtime) {
        runtime.whenStep("register-occupant").thenFail("UNKNOWN_ROOM", false);

        var process = runtime.start("group-checkin", "ROOMS-T2", group("999"));

        assertThat(process).isFailed();
    }
}
