package io.mateu.workflow.integration.polling;

import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.EngineApiAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * Polling triggers over REST — {@code /workflow/api/poll-triggers}: how each is doing (cursor, last run, next run,
 * failures) and run-now. Same access rule as the rest of {@code /workflow/api/**} ({@link EngineApiAccess}). Pause
 * and resume are the event triggers' ({@code /workflow/api/events/triggers/...}): a poll is a trigger.
 *
 * <p>An application that component-scans {@code io.mateu.workflow} picks this controller up even with polling
 * disabled ({@code workflow.poll.enabled=false}), so it takes the scheduler as an {@link ObjectProvider} and answers
 * 404 when there is none, instead of failing the application's start.
 */
@RestController
@RequestMapping("/workflow/api/poll-triggers")
@Tag(name = "Polling triggers", description = "Triggers that poll a system that cannot push, and start a process per new item.")
public class PollTriggerRestController {

    private final ObjectProvider<PollTriggers> scheduler;
    private final MessageApiProperties apiProperties;

    public PollTriggerRestController(ObjectProvider<PollTriggers> scheduler, MessageApiProperties apiProperties) {
        this.scheduler = scheduler;
        this.apiProperties = apiProperties;
    }

    private PollTriggers polls() {
        var polls = scheduler.getIfAvailable();
        if (polls == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Polling triggers are not enabled here (workflow.poll.enabled)");
        }
        return polls;
    }

    /** A trigger's state, as listed. */
    public record PollTriggerView(String workflowId, String triggerId, String cursor, boolean initialized,
                                  String nextRunAt, String lastRunAt, String lastOutcome, String lastError,
                                  Integer lastFound, Integer lastStarted, int consecutiveFailures, boolean inFlight,
                                  boolean failing, String summary) {

        static PollTriggerView of(PollState s, boolean failing) {
            return new PollTriggerView(s.workflowId(), s.triggerId(), s.cursor(), s.initialized(), text(s.nextRunAt()),
                    text(s.lastRunAt()), s.lastOutcome() == null ? null : s.lastOutcome().name(), s.lastError(),
                    s.lastFound(), s.lastStarted(), s.consecutiveFailures(), s.inFlight(), failing,
                    PollTriggerHealth.summary(s));
        }

        private static String text(java.time.Instant instant) {
            return instant == null ? null : instant.toString();
        }
    }

    @GetMapping
    @Operation(operationId = "listPollTriggers", summary = "Every polling trigger that has run, and how it is doing")
    public List<PollTriggerView> list(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey) {
        EngineApiAccess.verify(apiProperties, apiKey);
        var polls = polls();
        return polls.states().stream().map(s -> PollTriggerView.of(s, polls.failing(s))).toList();
    }

    @PostMapping("/{workflowId}/{triggerId}/run")
    @Operation(operationId = "runPollTriggerNow", summary = "Make a polling trigger due now (it runs on the next tick)")
    public PollTriggerView runNow(@Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                                  @PathVariable("workflowId") String workflowId, @PathVariable("triggerId") String triggerId) {
        EngineApiAccess.verify(apiProperties, apiKey);
        var polls = polls();
        if (!polls.runNow(workflowId, triggerId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "No polling trigger '" + triggerId + "' of workflow '"
                    + workflowId + "' has run yet");
        }
        var state = polls.state(workflowId, triggerId).orElseThrow();
        return PollTriggerView.of(state, polls.failing(state));
    }
}
