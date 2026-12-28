package io.mateu.workflow.infra.in.ui.pages.steps;

import io.mateu.core.infra.declarative.orchestrators.crud.FilteredAutoCrud;
import io.mateu.uidl.annotations.ListToolbarButton;
import io.mateu.uidl.annotations.ReadOnly;
import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.data.Pageable;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.dtos.events.integration.RetryStepExecutionRequested;
import io.mateu.workflow.application.usecases.stepexecution.retry.RetryStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.retry.RetryStepExecutionUseCase;
import io.mateu.workflow.infra.in.ui.adapters.StepExecutionsCrudAdapter;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.usecases.process.operate.OperatorAudit;
import io.mateu.workflow.security.AuthorizationContext;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;

import java.util.List;

@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Service
@Scope("prototype")
@RequiredArgsConstructor
@ReadOnly
public class StepExecutions extends FilteredAutoCrud<StepExecutionFilters, StepExecutionRow> {

    final io.mateu.workflow.application.out.UpstreamEventPublisher upstreamEventPublisher;
    final StepExecutionsCrudAdapter stepExecutionsCrudAdapter;
    final RetryStepExecutionUseCase retryStepExecutionUseCase;

    /** The gate REST and the MCP tools go through; absent in hand-built instances. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessOperationsService> operations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.StepExecutionRepository> steps;

    @Override
    public Class filtersClass() {
        return StepExecutionFilters.class;
    }

    @Override
    public CrudStore<StepExecutionRow> store() {
        return stepExecutionsCrudAdapter.repository();
    }

    @Override
    public ListingData<StepExecutionRow> fetchRows(String searchText, StepExecutionFilters filters, Pageable pageable, HttpRequest httpRequest) {
        return stepExecutionsCrudAdapter.search(searchText, filters, pageable, httpRequest);
    }

    @Override
    public String title() {
        return "Steps";
    }

    @ListToolbarButton(rowsSelectedRequired = true)
    public void retry(List<StepExecutionRow> selectedRows) {
        // Requested, not performed here: the event goes to the pod that owns the process, so it carries the process
        // id. Both that id and who may retry come from the step as stored: the rows arrive from the browser, and
        // the engine retries the step a row names whatever process the row says it is of.
        var store = steps == null ? null : steps.getIfAvailable();
        var gate = operations == null ? null : operations.getIfAvailable();
        var caller = io.mateu.workflow.infra.in.ui.pages.process.operate.OperationForms.caller();
        var requests = new java.util.ArrayList<RetryStepExecutionRequested>();
        for (var row : selectedRows) {
            if (store == null) {
                requests.add(new RetryStepExecutionRequested(row.id(), row.processId(), asking(gate, row.processId(), caller)));
            } else {
                store.findById(row.id()).ifPresent(step ->
                        requests.add(new RetryStepExecutionRequested(row.id(), step.getProcessId(), asking(gate, step.getProcessId(), caller))));
            }
        }
        if (gate != null) {
            io.mateu.workflow.infra.in.ui.ConsoleRefusals.shown(() -> requests.forEach(request ->
                    gate.authorizeCommand(request.processId(), "retry a step of", caller)));
        }
        // One the engine would leave as it is does not hold the others back; the first of those is told.
        io.mateu.uidl.UserFacingException notNow = null;
        for (var request : requests) {
            try {
                if (gate != null) {
                    io.mateu.workflow.infra.in.ui.ConsoleRefusals.shownWhyNot(() -> gate.refusePickUpNotApplied(request.processId(),
                            request.stepExecutionId(), OperatorAudit.RETRY_STEP, caller));
                }
                upstreamEventPublisher.publish(request);
            } catch (io.mateu.uidl.UserFacingException refused) {
                notNow = notNow == null ? refused : notNow;
            }
        }
        if (notNow != null) {
            throw notNow;
        }
    }

    private static AuthorizationContext asking(ProcessOperationsService gate, String processId, AuthorizationContext caller) {
        return gate == null ? null : gate.asking(processId, caller);
    }
}
