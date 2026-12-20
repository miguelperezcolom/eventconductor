package com.example.series;

import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/** Season 2, deep dive 14 — HTTP_CALL (pms-stay): the stay is registered at the PMS with no worker. */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesHttpCallTest {

    private static final String STAY = "{\"id\": \"PMS-4411\", \"room\": {\"number\": \"311\", \"floor\": 3}}";

    @Test
    void theResponseIsMappedIntoVariablesAndA503IsRetried(WorkflowTestRuntime runtime) {
        var pms = runtime.whenHttpCall("pms-register").thenRespond(503, "{\"error\": \"maintenance\"}")
                .thenRespond(201, STAY);
        var p = runtime.start("pms-stay", "PMS-T1", Map.of("guest", "Lena Fischer", "arrival", "2026-12-22", "nights", 3));
        runtime.advanceTime(java.time.Duration.ofSeconds(5));        // the retry's backoff
        assertThat(p).isCompleted().hasPassedSteps("pms-register", "pms-registered")
                .hasVariable("pmsStayId", "PMS-4411").hasVariable("roomNumber", "311").hasVariable("floor", "3");
        assertThat(pms.requests()).hasSize(2);
        assertThat(String.valueOf(pms.lastRequest().get("body"))).contains("\"guest\":\"Lena Fischer\"", "\"nights\":3");
    }

    @Test
    void a4xxIsNotRetriedAndFailsTheStepAtOnce(WorkflowTestRuntime runtime) {
        var pms = runtime.whenHttpCall("pms-register").thenRespond(422, "{\"error\": \"arrival_in_past\"}");
        var p = runtime.start("pms-stay", "PMS-T2", Map.of("guest", "Ines Costa", "arrival", "2026-12-01", "nights", 2));
        assertThat(p).isFailed().hasStepStatus("pms-register", StepExecutionStatus.ERROR)
                .hasNotPassedSteps("pms-registered").doesNotHaveVariable("pmsStayId");
        assertThat(pms.requests()).hasSize(1);
    }
}
