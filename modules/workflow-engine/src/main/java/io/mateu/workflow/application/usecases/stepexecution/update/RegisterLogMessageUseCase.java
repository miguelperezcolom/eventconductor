package io.mateu.workflow.application.usecases.stepexecution.update;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.dtos.MessageType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class RegisterLogMessageUseCase {

    final StepExecutionRepository repository;
    final LogMessageRepository logMessageRepository;
    final ProcessRepository processRepository;

    /** Optional (field-injected): a detached task's log line goes to its owner, not to a process log. */
    io.mateu.workflow.application.detached.DetachedTaskReplies detachedTaskReplies;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDetachedTaskReplies(io.mateu.workflow.application.detached.DetachedTaskReplies detachedTaskReplies) {
        this.detachedTaskReplies = detachedTaskReplies;
    }

    public void handle(RegisterLogMessageCommand command) {
        if (io.mateu.workflow.application.detached.DetachedTasks.isDetached(command.stepId())) {
            if (detachedTaskReplies != null) {
                detachedTaskReplies.routeLog(command.stepId(), command.messageType(), command.message());
            }
            return;
        }
        var execution = repository.findById(command.stepId()).orElseThrow();

        logMessageRepository.save(new LogMessage(
                UUID.randomUUID().toString(),
                EngineClock.now(),
                execution.getProcessId(),
                execution.id(),
                command.messageType().name(),
                command.message(),
                "x"
        ));

    }

}
