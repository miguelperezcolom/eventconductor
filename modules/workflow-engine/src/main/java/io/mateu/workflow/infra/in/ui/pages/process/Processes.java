package io.mateu.workflow.infra.in.ui.pages.process;

import io.mateu.core.infra.declarative.orchestrators.crud.Crud;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.annotations.ListToolbarButton;
import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.annotations.PageWidth;
import io.mateu.uidl.annotations.PageWidthStyle;
import io.mateu.uidl.data.SearchRequest;
import io.mateu.uidl.fluent.GridLayout;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.dtos.events.domain.ProcessCancellationRequested;
import io.mateu.workflow.dtos.events.integration.RestartProcessRequested;
import io.mateu.workflow.dtos.events.integration.RetryProcessRequested;
import io.mateu.workflow.application.usecases.process.create.CreateProcessCommand;
import io.mateu.workflow.application.usecases.process.create.CreateProcessUseCase;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessCommand;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.infra.in.ui.adapters.SimpleProcessCrudAdapter;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.security.CallerResolver;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

// Mateu 271 folded the old CrudAdapter/AutoNamedView extension points into the Crud page and
// made Navigable<Detail,Id>.view() return the (generic) Detail type. The process detail is a
// rich SimpleProcessViewModel that differs from the ProcessRow shown in the list, so this page
// extends Crud directly with Object view/editor types (as the old adapter did, which returned
// Object) instead of AutoCrud/FilteredAutoCrud, which pin View = Row. The creation form is named
// (CreateProcessForm) so the Crud renders its fields; create() below turns a submit into a process.
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Service
@Scope("prototype")
@RequiredArgsConstructor
// Full width (uncapped) so the process table and the wide monitoring graph use the whole screen.
@PageWidth(PageWidthStyle.FULL_WIDTH)
public class Processes extends Crud<Object, Object, CreateProcessForm, ProcessFilters, ProcessRow, String> {

    final SimpleProcessCrudAdapter processCrudAdapter;
    final io.mateu.workflow.application.services.CommandDispatcher commandDispatcher;
    final RetryProcessUseCase retryProcessUseCase;
    final CreateProcessUseCase createProcessUseCase;
    final CallerResolver callerResolver;
    // A provider, as Schedules holds its resolver: the page's own state must not reach into the service
    // (its repositories are proxies the page's serializer cannot write).
    final org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.BatchOperationService> batchOperations;
    // A provider too, for the same reason: to tell, after create, whether the process exists.
    final org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.ProcessRepository> processes;
    // Namespace isolation for New: the REST and MCP doors refuse a start in a namespace the caller is not granted
    // (ProcessOperationsService), and the use case this page calls does not, so the page asks too. Field-injected,
    // as a provider, so the constructor (and what the page's state serializes) stays as it was.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.NamespaceAccess> namespaceAccess;

    // The gate REST and the MCP tools go through, asked for every selected row: the rows arrive from the browser, so
    // what the listing showed says nothing about them. A provider and field-injected, as the one above.
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessOperationsService> operations;

    @Override
    public Class<ProcessFilters> filtersClass() {
        return ProcessFilters.class;
    }

    @Override
    public Class<ProcessRow> rowClass() {
        return ProcessRow.class;
    }

    // Processes are a scannable, columnar listing — keep it a table rather than letting the auto
    // weight-engine fall back to cards.
    @Override
    public GridLayout gridLayout() {
        return GridLayout.table;
    }

    public CrudStore<ProcessRow> store() {
        return processCrudAdapter.repository();
    }

    @Override
    public ListingData<ProcessRow> search(SearchRequest searchRequest, HttpRequest httpRequest) {
        return processCrudAdapter.search(searchRequest.searchText(),
                (ProcessFilters) searchRequest.filters(), searchRequest.pageable(), httpRequest, callerResolver.current());
    }

    @Override
    public Object view(String id, HttpRequest httpRequest) {
        return processCrudAdapter.getView(id, httpRequest);
    }

    /**
     * A process's page — this crud's header and toolbar (the back arrow, the process's own buttons in their
     * place) around {@code view} — drawn by the same code the view route draws it with, under the id and
     * route the page on screen says it has. For an action of the page that has to redraw it whole
     * ({@link SimpleProcessViewModel#refresh}): answered with the bare view model instead, the page was
     * replaced by a reflected form of it, without the back arrow and with its buttons on the wrong side.
     *
     * @return the replacement fragment, or null when the request does not say which page sent it
     */
    public Object viewPage(Object view, HttpRequest httpRequest) {
        var pageId = io.mateu.core.infra.declarative.orchestrators.RoutedPage.id(httpRequest);
        if (pageId == null) {
            return null;
        }
        // What ActionOnViewActionHandler does when a page's button answers its record: the page, redrawn in place.
        httpRequest.setAttribute("selectedItem", view);
        var page = wrapView("view", view,
                io.mateu.core.infra.declarative.orchestrators.crud.routeresolvers.ViewRouteResolver
                        .createViewComponent(httpRequest, view, this),
                pageId, io.mateu.core.infra.declarative.orchestrators.RoutedPage.route(httpRequest), httpRequest);
        return new io.mateu.dtos.UIFragmentDto(pageId, page, page.initialData(), null,
                io.mateu.dtos.UIFragmentActionDto.Replace, null);
    }

    @Override
    public Object edit(String id, HttpRequest httpRequest) {
        return processCrudAdapter.getView(id, httpRequest);
    }

    @Override
    public Class<CreateProcessForm> creationFormClass() {
        return CreateProcessForm.class;
    }

    @Override
    public CreateProcessForm creationForm(HttpRequest httpRequest) {
        return (CreateProcessForm) processCrudAdapter.getCreationForm(httpRequest);
    }

    @Override
    public String save(HttpRequest httpRequest) {
        // Editing a process is not a thing — the detail view is read-only — so the Crud's save,
        // which only ever fires from an edit form, has no work here.
        throw new UnsupportedOperationException();
    }

    /**
     * Starts a process from the "new process" form. The Crud's own Create button fires this (the
     * reserved {@code create} action) — the creation form's fields arrive in the component state,
     * from which they are read back typed. It goes through the same door an upstream event does:
     * the input is bounds-checked here, since a value pasted into a page reaches the same columns,
     * and the caller is resolved at the request rather than on whatever thread the use case runs on.
     *
     * <p>Returns the new id, which is what the Crud navigates to — landing on the new process's
     * detail — so the form does not have to describe where to go next.
     *
     * <p>The engine treats a business key as an idempotency key: a creation for a key another run holds
     * (and its definition does not let go, see {@code businessKeyPolicy}) is dropped with a log line. The
     * page then navigated to an id that was never created and showed «not found», saying nothing about
     * why. So it checks: no process under the new id means it was not created, and the operator is told
     * so — and which process holds the key.
     */
    @Override
    public String create(HttpRequest httpRequest) {
        var form = httpRequest.getComponentState(CreateProcessForm.class);
        InputLimits.checkIdentifier(form.workflowDefinitionId, "workflowDefinitionId");
        InputLimits.checkIdentifier(form.businessKey, "businessKey");
        io.mateu.workflow.input.ReservedBusinessKeys.refuseReserved(form.businessKey);
        var variables = io.mateu.workflow.infra.in.ui.VariableRows.listed(form.variables);
        InputLimits.checkNamedValues(variables, Variable::name, Variable::value, "this process");

        var processId = UUID.randomUUID().toString();
        // A definition the caller may not start (requiredRoles/requiredScopes, another namespace) is refused by
        // the use case: shown as what it is — "Not allowed", naming the grant — not as an unexpected error.
        var caller = callerResolver.current();
        var namespaces = namespaceAccess == null ? null : namespaceAccess.getIfAvailable();
        io.mateu.workflow.infra.in.ui.ConsoleRefusals.shown(() -> {
            if (namespaces != null) {
                namespaces.refuseIfHidden(form.workflowDefinitionId, caller,
                        "start workflow '" + form.workflowDefinitionId + "'");
            }
        });
        refuseIfSentElsewhere(form, variables, caller);
        io.mateu.workflow.infra.in.ui.ConsoleRefusals.shown(() -> createProcessUseCase.handle(new CreateProcessCommand(
                processId,
                form.workflowDefinitionId,
                form.businessKey,
                variables,
                null,
                caller)));
        requireCreated(processId, form.businessKey);
        return processId;
    }

    /**
     * In a sharded fleet, a business key another shard has: the start goes there, and the operator is told so instead
     * of being taken to a process this shard does not have.
     */
    private void refuseIfSentElsewhere(CreateProcessForm form, List<Variable> variables,
                                       io.mateu.workflow.security.AuthorizationContext caller) {
        var starts = operations == null ? null : operations.getIfAvailable();
        if (starts == null) {
            return;
        }
        io.mateu.workflow.infra.in.ui.ConsoleRefusals.shown(() -> {
            io.mateu.workflow.application.services.ProcessOperationsService.Elsewhere elsewhere;
            try {
                elsewhere = starts.sendElsewhere(form.workflowDefinitionId, form.businessKey, variables, caller, null);
            } catch (io.mateu.workflow.application.services.ProcessOperationsService.BusinessKeyTakenException e) {
                throw new io.mateu.uidl.UserFacingException("Process not created", e.getMessage());
            }
            if (elsewhere != null) {
                throw new io.mateu.uidl.UserFacingException("Start sent to another shard", elsewhere.detail()
                        + " Look for it in the list by its business key.");
            }
        });
    }

    /** Fails with a message for the operator when the process {@code processId} was not created. */
    void requireCreated(String processId, String businessKey) {
        var repository = processes == null ? null : processes.getIfAvailable();
        if (repository == null || repository.findById(processId).isPresent()) {
            return;
        }
        var holder = businessKey == null || businessKey.isBlank() ? null
                : repository.findByBusinessKey(businessKey).orElse(null);
        if (holder != null) {
            throw new io.mateu.uidl.UserFacingException("Process not created",
                    "There is already a process with business key '" + businessKey + "' (" + holder.getId()
                            + ", " + holder.getStatus() + "). A business key identifies one process: use another"
                            + " one, or open that process.");
        }
        throw new io.mateu.uidl.UserFacingException("Process not created",
                "The engine did not create the process. Check the engine log for the reason.");
    }

    @Override
    public void deleteAllById(List<String> ids, HttpRequest httpRequest) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean canEdit() {
        return false;
    }

    @Override
    public boolean canDelete() {
        return false;
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public String saveLabel() {
        return "Create";
    }

    /**
     * Picks the selected processes up where they stopped: the steps that failed or were cancelled
     * run again, the ones that succeeded are left alone.
     *
     * <p>Applied to a selection, so it is applied to whatever the operator ticked — including
     * processes it makes no sense for. The engine is what decides: a process that is not ERROR or
     * CANCELLED is left alone and says so in the log, rather than this page trying to guess which
     * rows qualify from a list that may already be out of date by the time the click lands.
     */
    @ListToolbarButton(rowsSelectedRequired = true)
    @Label("Retry from failure")
    public Object retry(List<ProcessRow> selectedRows) {
        // Requested, not performed here — the process belongs to the pod holding its
        // partition, and this is whichever pod served the click.
        return onAllowed(selectedRows, "retry", id -> new RetryProcessRequested(id, asking(id)));
    }

    /**
     * Runs the selected processes again from the top, including the steps that already succeeded.
     * Asks first: in bulk, this is the more expensive of the two by some margin.
     */
    @ListToolbarButton(rowsSelectedRequired = true, confirmationRequired = true)
    @Label("Restart from the beginning")
    public Object restart(List<ProcessRow> selectedRows) {
        return onAllowed(selectedRows, "restart", id -> new RestartProcessRequested(id, asking(id)));
    }

    /**
     * Stops the selected processes: each one and its live steps are marked cancelled and the
     * workers are told. Asks first — a running process is being stopped mid-flight, and in bulk
     * that is a lot of work abandoned at once.
     *
     * <p>Like retry and restart, applied to whatever the operator ticked. A process that is
     * already finished is left alone by the engine rather than filtered out here, where the list
     * may be out of date by the time the click lands.
     */
    @ListToolbarButton(rowsSelectedRequired = true, confirmationRequired = true)
    // No message: the dialog says how many processes are selected.
    @io.mateu.uidl.annotations.Action(confirmationRequired = true, rowsSelectedRequired = true,
            confirmationTitle = "Cancel processes", confirmationText = "Cancel processes",
            confirmationDenialText = "Keep running")
    @Label("Cancel")
    public Object cancel(List<ProcessRow> selectedRows) {
        return onAllowed(selectedRows, "cancel", id -> new ProcessCancellationRequested(null, id));
    }

    /** Who is at the console, as the request carries them. */
    private io.mateu.workflow.security.AuthorizationContext asking(String processId) {
        var gate = operations == null ? null : operations.getIfAvailable();
        return gate == null || callerResolver == null ? null : gate.asking(processId, callerResolver.current());
    }

    /**
     * Asks for {@code command} on each selected process the caller may operate on. A row that is refused does not
     * hold the others back.
     *
     * @return null when every row was asked for; otherwise the message saying how many were not, and why
     */
    private io.mateu.uidl.data.Message onAllowed(List<ProcessRow> selectedRows, String operation,
                                                 java.util.function.Function<String, io.mateu.workflow.ddd.DomainEvent> command) {
        var gate = operations == null ? null : operations.getIfAvailable();
        var caller = gate == null ? null : callerResolver.current();
        var refused = new java.util.ArrayList<String>();
        var notNow = new java.util.ArrayList<String>();
        selectedRows.forEach(row -> {
            try {
                if (gate != null) {
                    gate.authorizeCommand(row.id(), operation, caller);
                    if (!"cancel".equals(operation)) {
                        gate.refusePickUpNotApplied(row.id(), null, operation, caller);
                    }
                }
            } catch (io.mateu.workflow.application.services.ProcessOperationsService.ProcessStateConflictException e) {
                notNow.add(e.getMessage());
                return;
            } catch (io.mateu.workflow.security.FlowAuthorizationDeniedException
                     | io.mateu.workflow.application.services.ProcessOperationsService.ProcessNotFoundException e) {
                refused.add(e.getMessage());
                return;
            }
            try {
                commandDispatcher.dispatch(command.apply(row.id()));
            } catch (io.mateu.workflow.application.services.ProcessOperationsService.ProcessNotFoundException e) {
                notNow.add(e.getMessage());
            }
        });
        if (refused.isEmpty() && notNow.isEmpty()) {
            return null;
        }
        var text = new java.util.ArrayList<String>();
        if (!refused.isEmpty()) {
            text.add("Not allowed to " + operation + " " + refused.size() + " of " + selectedRows.size()
                    + " selected process(es). " + refused.getFirst());
        }
        if (!notNow.isEmpty()) {
            text.add("Not possible now to " + operation + " " + notNow.size() + " of " + selectedRows.size()
                    + " selected process(es). " + notNow.getFirst());
        }
        return io.mateu.uidl.data.Message.builder()
                .variant(io.mateu.uidl.data.NotificationVariant.error)
                .text(String.join(" ", text))
                .build();
    }

    /**
     * Retries every process the filter on screen matches — not only the page, not only a selection — as a
     * batch operation, walked in the background (see the Batch operations page for its progress). Asks
     * first. A filter is required: an unfiltered list is never "all of them" by accident.
     */
    @ListToolbarButton(rowsSelectedRequired = false)
    @io.mateu.uidl.annotations.Action(confirmationRequired = true, confirmationTitle = "Retry all matching",
            confirmationMessage = "Retry every process this filter matches, in the background?",
            confirmationText = "Retry all", confirmationDenialText = "Cancel")
    @Label("Retry all matching")
    public io.mateu.uidl.data.Message retryAllMatching(HttpRequest httpRequest) {
        return batch(io.mateu.workflow.domain.batch.BatchOperationType.RETRY, httpRequest);
    }

    /** Cancels every process the filter on screen matches, as a batch operation. Asks first. */
    @ListToolbarButton(rowsSelectedRequired = false)
    @io.mateu.uidl.annotations.Action(confirmationRequired = true, confirmationTitle = "Cancel all matching",
            confirmationMessage = "Cancel every process this filter matches, in the background?",
            confirmationText = "Cancel all", confirmationDenialText = "Keep them")
    @Label("Cancel all matching")
    public io.mateu.uidl.data.Message cancelAllMatching(HttpRequest httpRequest) {
        return batch(io.mateu.workflow.domain.batch.BatchOperationType.CANCEL, httpRequest);
    }

    private io.mateu.uidl.data.Message batch(io.mateu.workflow.domain.batch.BatchOperationType type, HttpRequest httpRequest) {
        try {
            var created = batchOperations.getObject().create(type, processCrudAdapter.batchFilter(httpRequest), null,
                    callerResolver.current());
            return io.mateu.uidl.data.Message.builder()
                    .variant(io.mateu.uidl.data.NotificationVariant.success)
                    .text("Batch operation " + created.id() + " created: " + type + " over " + created.matched()
                            + " process(es). Follow it on the Batch operations page.")
                    .build();
        } catch (IllegalArgumentException | io.mateu.workflow.security.FlowAuthorizationDeniedException refused) {
            return io.mateu.uidl.data.Message.builder()
                    .variant(io.mateu.uidl.data.NotificationVariant.error)
                    .text(refused.getMessage())
                    .build();
        }
    }
}
