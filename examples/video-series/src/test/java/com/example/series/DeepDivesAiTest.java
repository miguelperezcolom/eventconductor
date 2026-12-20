package com.example.series;

import com.example.series.fakes.FakeLanguageModel;
import com.example.series.workers.GuestRequestHandlers;
import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestRuntime;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

/**
 * Season 2, deep dive 18 — LLM_CALL and AGENT (guest-request): the model's answer, held to its schema, decides whether
 * the agent is called at all.
 */
@EventConductorTest(properties = SeriesTests.NO_CRON)
class DeepDivesAiTest {

    private static Map<String, Object> request(String text) {
        return Map.of("guest", "Nora", "room", "204", "request", text);
    }

    @Test
    void theStandInsAreDeterministic() throws Exception {
        var model = new FakeLanguageModel();
        org.assertj.core.api.Assertions.assertThat(model.answer("I use a wheelchair"))
                .isEqualTo("{\"category\": \"accessibility\", \"needsStaff\": true}");
        org.assertj.core.api.Assertions.assertThat(model.answer("a surprise")).contains("party");
        org.assertj.core.api.Assertions.assertThat(model.answer("a surprise")).contains("family");
        var handlers = new GuestRequestHandlers();
        org.assertj.core.api.Assertions.assertThat(
                handlers.briefFrontDesk().handler().handle(Map.of("room", "204"), null).briefing()).contains("204");
        org.assertj.core.api.Assertions.assertThat(
                handlers.fileRequest().handler().handle(Map.of("category", "arrival"), null).filedUnder()).isEqualTo("arrival");
    }

    @Test
    void aRequestForTheStaffGoesToTheAgent(WorkflowTestRuntime runtime) {
        runtime.whenLlmCall("sort-request").thenAnswer("{\"category\": \"accessibility\", \"needsStaff\": true}");
        runtime.whenAgent("prepare").thenOutput("{\"actions\": [\"Move Nora to an accessible room\"]}");
        runtime.whenStep("brief-front-desk").thenComplete(Map.of("briefing", "done"));

        var process = runtime.start("guest-request", "REQ-T1", request("I use a wheelchair"));

        assertThat(process).isCompleted().hasPassedSteps("sort-request", "prepare", "brief-front-desk", "done")
                .hasVariable("category", "accessibility");
    }

    @Test
    void anAnswerThatDoesNotFitIsAskedAgainAndNoAgentIsCalledForTheRest(WorkflowTestRuntime runtime) {
        runtime.whenLlmCall("sort-request").thenInvalidAnswer("{\"category\": \"party\", \"needsStaff\": \"maybe\"}")
                .thenAnswer("{\"category\": \"arrival\", \"needsStaff\": false}");
        runtime.whenStep("file-request").thenComplete(Map.of("filedUnder", "arrival"));

        var process = runtime.start("guest-request", "REQ-T2", request("We will be late"));
        runtime.advanceTime(java.time.Duration.ofSeconds(5));        // the retry's backoff

        assertThat(process).isCompleted().hasPassedSteps("sort-request", "file-request", "done");
    }
}
