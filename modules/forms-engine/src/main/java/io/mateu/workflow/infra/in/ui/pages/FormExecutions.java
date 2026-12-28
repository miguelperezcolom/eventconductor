package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.core.infra.declarative.orchestrators.crud.AutoCrud;
import io.mateu.uidl.annotations.ListToolbarButton;
import io.mateu.uidl.annotations.Style;
import io.mateu.uidl.data.ListingData;
import io.mateu.uidl.data.SearchRequest;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.services.TaskCallers;
import io.mateu.workflow.application.services.TaskActionRefusedException;
import io.mateu.workflow.application.services.TaskInbox;
import io.mateu.workflow.application.services.TaskNotFoundException;
import io.mateu.workflow.domain.TaskCaller;
import io.mateu.workflow.infra.in.ui.security.SignedInUser;
import java.util.Optional;
import io.mateu.workflow.domain.FormExecution;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@Scope("prototype")
@RequiredArgsConstructor
@Style("width: 100%;")
@Slf4j
public class FormExecutions extends AutoCrud<FormExecution> {

    final FormExecutionRepository repository;
    final TaskInbox taskInbox;
    final TaskCallers taskCallers;

    /** Who the listing is being drawn for: the request's signed-in user, when a request said so. */
    private TaskCaller caller;

    /**
     * Every task <em>the person asking may see</em> — all of them for a task admin, which is who this
     * page is for; for anyone else, what the task lists and the REST API would show them (what the task
     * names, and what its form requires). A row here carries the task's variables and answers, so it is
     * held to the same rule as the task's own page.
     */
    @Override
    public CrudStore<FormExecution> store() {
        return new VisibleTasks(repository, taskInbox, caller != null ? caller : taskCallers.current());
    }

    /** The task store, narrowed to what one caller may see: listed, read, changed and deleted. */
    record VisibleTasks(FormExecutionRepository repository, TaskInbox taskInbox, TaskCaller caller)
            implements CrudStore<FormExecution> {

        @Override
        public Optional<FormExecution> findById(String id) {
            return repository.findById(id).filter(task -> taskInbox.sees(task, caller));
        }

        /**
         * Only a task admin changes a task's record here, and only one that exists. Everybody else works on a task
         * through its own page — claim, complete, release — whose rules this raw record would bypass: a candidate
         * could otherwise rewrite who holds it, its status or its answers, and nothing would tell the process.
         * A task is created by its process, never by hand.
         */
        @Override
        public String save(FormExecution task) {
            var stored = task.id() == null ? Optional.<FormExecution>empty() : repository.findById(task.id());
            if (stored.isEmpty()) {
                throw new UnsupportedOperationException("A task is created by its process, not by hand");
            }
            if (!taskInbox.sees(stored.get(), caller)) {
                // Not theirs to see is not theirs to overwrite either.
                throw new TaskNotFoundException(task.id());
            }
            if (!caller.admin()) {
                throw new TaskActionRefusedException("Only a task admin changes a task's record", true);
            }
            // Which process step the task answers, and on which form and namespace, is the process's to say, not
            // the record's: kept as stored, so a correction can never point the task's answer at another step.
            //
            // Written over the task as it is stored now, not as it was on the screen: one closed meanwhile (completed,
            // or cancelled by its process) is never opened again, nor its answers replaced by the ones it had then.
            // And the answers of an open task are written by whoever completes it.
            repository.update(task.id(), current -> !current.isOpen() && task.isOpen() ? null : task
                            .withFormId(current.formId())
                            .withProcessId(current.processId())
                            .withStepId(current.stepId())
                            .withStepExecutionId(current.stepExecutionId())
                            .withNamespace(current.namespace())
                            .withAttempt(current.attempt())
                            .withSubmittedAt(current.submittedAt())
                            .withValues(current.isOpen() ? current.values() : task.values()))
                    .orElseThrow(() -> {
                        var refused = new TaskActionRefusedException("Task " + task.id()
                                + " is closed, and a closed task is not opened again: its step is over. Open its"
                                + " record again to correct it as it is.", false);
                        return new io.mateu.uidl.UserFacingException("Not saved", refused.getMessage(), refused);
                    });
            return task.id();
        }

        @Override
        public List<FormExecution> findAll() {
            return repository.findAll().stream().filter(task -> taskInbox.sees(task, caller)).toList();
        }

        /**
         * Only a task admin deletes a task: a pending one deleted leaves its process waiting for an answer that will
         * never come. A candidate claims, completes or releases it instead.
         */
        @Override
        public void deleteAllById(List<String> ids) {
            if (!caller.admin()) {
                throw new TaskActionRefusedException("Only a task admin deletes a task", true);
            }
            var deleted = ids.stream().filter(id -> findById(id).isPresent()).toList();
            log.warn("task admin {} deleted tasks {}", caller.subject(), deleted);
            repository.deleteAllById(deleted);
        }
    }

    /** A task is created by its process: no "New" button. */
    @Override
    public boolean canCreate() {
        return false;
    }

    /**
     * Edit and Delete are offered to a task admin only — the store refuses everybody else anyway, and a button
     * that always answers "forbidden" is no button. Everybody else may still open a record and read it.
     */
    @Override
    public boolean canEdit() {
        return taskAdmin();
    }

    @Override
    public boolean canDelete() {
        return taskAdmin();
    }

    private boolean taskAdmin() {
        return (caller != null ? caller : taskCallers.current()).admin();
    }

    @ListToolbarButton(rowsSelectedRequired = true)
    public void claim(List<FormExecution> selectedRows) {
      log.info("claiming " + selectedRows.size() + " rows");
    }

    /**
     * Shortens the {@code processId} shown in the listing to an ellipsis plus the last segment of
     * the UUID (…a1b2c3d4). This only rewrites the rows returned for display; the stored value is
     * untouched and the editor still loads the full id via {@code buildNamedView}, so nothing
     * shortened is ever saved back.
     */
    @Override
    public ListingData<FormExecution> search(SearchRequest request, HttpRequest httpRequest) {
        caller = taskCallers.forUser(SignedInUser.name(httpRequest).orElse(null));
        var data = super.search(request, httpRequest);
        var page = data.page();
        if (page == null || page.content() == null) {
            return data;
        }
        return data.withPage(
                page.withContent(page.content().stream().map(this::withShortProcessId).toList()));
    }

    private FormExecution withShortProcessId(FormExecution row) {
        var processId = row.processId();
        if (processId == null || processId.isBlank()) {
            return row;
        }
        int lastHyphen = processId.lastIndexOf('-');
        var shortId = lastHyphen < 0 ? processId : "…" + processId.substring(lastHyphen + 1);
        return row.withProcessId(shortId);
    }
}
