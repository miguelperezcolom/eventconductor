package io.mateu.workflow.infra.in.async.processupstreamevent.upstreameventhandlers;

import io.mateu.workflow.application.usecases.stepexecution.update.RegisterTaskResourceUseCase;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.ddd.DomainEventHandler;
import io.mateu.workflow.dtos.events.integration.TaskResourceCreated;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** A worker attached a resource (a named link) to the process of the task it runs (2.50). */
@Service
@RequiredArgsConstructor
public class TaskResourceCreatedEventHandler implements DomainEventHandler<TaskResourceCreated> {

    final RegisterTaskResourceUseCase registerTaskResourceUseCase;

    @Override
    public Class<? extends DomainEvent> eventClass() {
        return TaskResourceCreated.class;
    }

    @Override
    public void handle(TaskResourceCreated e) {
        registerTaskResourceUseCase.handle(e.taskExecutionId(), e.resourceId(), e.resourceType(), e.resourceName(),
                e.resourceUrl());
    }
}
