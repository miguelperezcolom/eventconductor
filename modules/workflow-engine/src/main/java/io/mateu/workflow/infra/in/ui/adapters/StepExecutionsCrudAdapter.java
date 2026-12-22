package io.mateu.workflow.infra.in.ui.adapters;

import io.mateu.uidl.data.*;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.StepExecutionSummary;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.infra.in.ui.pages.steps.StepExecutionFilters;
import io.mateu.workflow.infra.in.ui.pages.steps.StepExecutionRow;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;

import static io.mateu.uidl.Humanizer.toUpperCaseFirst;

@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Service
@RequiredArgsConstructor
public class StepExecutionsCrudAdapter {

    final StepExecutionRepository repository;

    /** Who may read a process (namespace isolation, flow authorization); absent in hand-built instances: everyone. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessAccess> processAccess;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.ProcessRepository> processes;

    /**
     * Whether the caller may read the process a step belongs to — asked only while a rule is on, so the page
     * costs what it did otherwise. A step whose process is gone is nobody's to hide.
     */
    public boolean readable(String processId, io.mateu.workflow.security.AuthorizationContext caller) {
        var access = processAccess == null ? null : processAccess.getIfAvailable();
        var store = processes == null ? null : processes.getIfAvailable();
        if (access == null || !access.enforcing() || store == null || processId == null) {
            return true;
        }
        return store.findById(processId)
                .map(process -> access.permits(process.getWorkflowDefinitionId(), caller)).orElse(true);
    }
    final DateTimeFormatter dtf = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public ListingData<StepExecutionRow> search(String searchText, StepExecutionFilters filters, Pageable pageable, HttpRequest httpRequest) {
        // SearchActionHandler passes filters = null; the filter values only travel in the component state
        boolean onlyErrors = filters != null && Boolean.TRUE.equals(filters.onlyErrors())
                || filters == null && SimpleProcessCrudAdapter.stateFlag(httpRequest, "onlyErrors");
        // Filtering, ordering and paging all happen in the store. Doing them here meant loading
        // every step execution — the engine's largest table, step JSON and all — to paint ten rows.
        // Narrowed in the query to the processes the caller may read, so the total and the search count only those.
        var caller = io.mateu.workflow.infra.in.ui.pages.process.operate.OperationForms.caller();
        var access = processAccess == null ? null : processAccess.getIfAvailable();
        var found = repository.searchSummaries(searchText, onlyErrors, pageable.page(), pageable.size(),
                access == null ? null : access.readableDefinitionIds(caller));
        List<StepExecutionRow> page = found.content().stream()
                .filter(summary -> readable(summary.processId(), caller)).map(this::map).toList();
        // The page served, not the page asked for — see SimpleProcessCrudAdapter.
        return new ListingData<>(new Page<>(
                searchText, found.pageSize(), found.pageNumber(), found.totalElements(), page));
    }

    private StepExecutionRow map(StepExecution stepExecution) {
        return map(StepExecutionSummary.from(stepExecution));
    }

    private StepExecutionRow map(StepExecutionSummary summary) {
        return new StepExecutionRow(
                summary.id(),
                summary.processId(),
                summary.stepId(),
                mapStatus(summary.status()),
                summary.startedAt() != null ? summary.startedAt().format(dtf) : null,
                summary.attemptCount());
    }

    private Status mapStatus(StepExecutionStatus status) {
        StatusType statusType = switch (status) {
            case CREATED -> StatusType.NONE;
            case PENDING, WAITING_ON_LOCK -> StatusType.INFO;
            case RUNNING, AWAITING_RETRY, REVIEW_REQUIRED -> StatusType.WARNING;
            case COMPLETED -> StatusType.SUCCESS;
            case CANCELLED, ERROR, TIMEOUT -> StatusType.DANGER;
        };
        return new Status(statusType, toUpperCaseFirst(status.name()));
    }

    public CrudStore<StepExecutionRow> repository() {
        return new CrudStore<StepExecutionRow>() {
            @Override
            public Optional<StepExecutionRow> findById(String id) {
                var caller = io.mateu.workflow.infra.in.ui.pages.process.operate.OperationForms.caller();
                return repository.findById(id).filter(step -> readable(step.getProcessId(), caller))
                        .map(StepExecutionsCrudAdapter.this::map);
            }

            @Override
            public String save(StepExecutionRow entity) {
                throw new UnsupportedOperationException();
            }

            @Override
            public List<StepExecutionRow> findAll() {
                var caller = io.mateu.workflow.infra.in.ui.pages.process.operate.OperationForms.caller();
                return repository.findAll().stream().filter(step -> readable(step.getProcessId(), caller))
                        .map(StepExecutionsCrudAdapter.this::map).toList();
            }

            @Override
            public void deleteAllById(List<String> selectedIds) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
