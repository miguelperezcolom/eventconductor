package io.mateu.workflow.infra.in.async.processdomainevent.domaineventhandlers;

import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.application.usecases.process.resume.ResumedProcessDriver;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.events.domain.OperationLeftUnfinished;
import io.mateu.workflow.ddd.DomainEventHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Finishes an operation that a fault cut short after it stored its process. Both ways are idempotent. */
@Service
@RequiredArgsConstructor
public class OperationLeftUnfinishedEventHandler implements DomainEventHandler<OperationLeftUnfinished> {

    final CancelProcessUseCase cancelProcessUseCase;
    final ResumedProcessDriver driver;

    @Override
    public Class<? extends DomainEvent> eventClass() {
        return OperationLeftUnfinished.class;
    }

    @Override
    public void handle(OperationLeftUnfinished e) {
        if (e.cancel()) {
            cancelProcessUseCase.finish(e.processId());
        } else {
            driver.processResumed(e.processId());
        }
    }
}
