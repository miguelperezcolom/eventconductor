package io.mateu.workflow.application.usecases.checktimeout;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.usecases.checktimeout.checksteptimeout.CheckStepTimeoutCommand;
import io.mateu.workflow.application.usecases.checktimeout.checksteptimeout.CheckStepTimeoutHandler;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

@Service
@RequiredArgsConstructor
public class CheckTimeoutUseCase {

    final StepExecutionRepository stepExecutionRepository;
    final ProcessRepository processRepository;
    final CheckStepTimeoutHandler checkTimeoutUseCase;
    final io.mateu.workflow.application.usecases.checktimeout.escalateusertask.EscalateUserTaskHandler escalateUserTaskHandler;

    public void handle(CheckTimeoutCommand command) {
        var now = EngineClock.now();
        // Only the steps whose materialised deadline has already passed are candidates — the same
        // filter the global scan used to find this process. This avoids loading every live step and
        // deserialising its JSON just to recompute a deadline already on the row; the timeout()>0
        // check below still excludes pure TIMER steps (whose deadline is a due moment, not a
        // timeout) so their firing stays with the timer path.
        var due = stepExecutionRepository.findDueByProcessId(command.processId(), now).stream()
                .filter(se -> se.getStartedAt() != null)
                .toList();
        var expired = due.stream()
                .filter(se -> {
                    var step = pojoFromJson(se.getStepJson(), Step.class);
                    // A step bounded only by its group's timeout can time out too (never a TIMER).
                    if (!step.hasTimeLimit() && (step.type() == io.mateu.workflow.domain.aggregates.StepType.TIMER
                            || se.groupDeadline() == null)) {
                        return false;
                    }
                    var limit = se.currentDeadline();
                    return limit != null && limit.isBefore(now) && se.deadlineReached();
                })
                .toList();
        // A USER_TASK's deadline is also its next escalation. One whose time limit has expired times
        // out instead — the limit wins — so an escalation is only fired on a step that is still in time.
        var escalating = due.stream()
                .filter(se -> !expired.contains(se))
                .filter(se -> !se.escalationsDue(now).isEmpty())
                .toList();
        if (expired.isEmpty() && escalating.isEmpty()) {
            return;
        }
        // A paused process freezes its step clocks: nothing may time out until it is resumed
        // (on resume the startedAt shift pushes the deadlines forward by the pause duration).
        // The process is only looked up when a step would otherwise fire.
        if (isPaused(command.processId())) {
            return;
        }
        expired.forEach(se -> checkTimeoutUseCase.handle(new CheckStepTimeoutCommand(se.id())));
        escalating.forEach(se -> escalateUserTaskHandler.handle(se.id()));
    }

    private boolean isPaused(String processId) {
        return processRepository.findById(processId)
                .map(process -> ProcessStatus.PAUSED.equals(process.getStatus()))
                .orElse(false);
    }

}
