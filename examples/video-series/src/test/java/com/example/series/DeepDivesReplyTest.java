package com.example.series;

import com.example.series.workers.ReplyHandlers;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import io.mateu.workflow.worker.api.TaskFailure;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Season 2, deep dive 16 — REPLY (restaurant-table): one answer per way out of the CHOICE, given before the kitchen
 * is told; a failure before the REPLY gives none.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesReplyTest {

    private static Map<String, Object> table(String restaurant, String time) {
        return Map.of("restaurant", restaurant, "time", time, "guests", "2");
    }

    @Test
    void theWorkersAreDeterministic() throws Exception {
        var find = new ReplyHandlers().findTable().handler();
        org.assertj.core.api.Assertions.assertThat(find.handle(table("terrace", "21:00"), null).tableId()).isEqualTo("T-7");
        org.assertj.core.api.Assertions.assertThat(find.handle(table("terrace", "20:30"), null).free()).isFalse();
        assertThatThrownBy(() -> find.handle(table("rooftop", "21:00"), null))
                .isInstanceOf(TaskFailure.class).hasMessageContaining("no restaurant called rooftop");
    }

    @Test
    void aFreeTableIsConfirmedAndTheKitchenToldAfterwards(WorkflowTestRuntime runtime) {
        runtime.whenStep("find-table").thenComplete(Map.of("free", "true", "tableId", "T-7", "otherTimes", ""));
        runtime.whenStep("tell-kitchen").thenComplete(Map.of("kitchenTicket", "K-T-7"));

        var process = runtime.start("restaurant-table", "TABLE-T1", table("terrace", "21:00"));

        assertThat(process).isCompleted().hasPassedSteps("confirm-table", "tell-kitchen", "done")
                .hasReplied("{\"tableId\": \"T-7\", \"time\": \"21:00\"}");
    }

    @Test
    void aFullRestaurantIsAnAnswerWithOtherTimes(WorkflowTestRuntime runtime) {
        runtime.whenStep("find-table").thenComplete(Map.of("free", "false", "tableId", "", "otherTimes", "19:00, 22:00"));

        var process = runtime.start("restaurant-table", "TABLE-T2", table("terrace", "20:30"));

        assertThat(process).isCompleted().hasPassedSteps("offer-times", "done")
                .hasReplied("{\"tableId\": null, \"otherTimes\": \"19:00, 22:00\"}");
    }
}
