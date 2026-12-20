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

        @Override
        public String save(FormExecution task) {
            // A task that exists and is not theirs to see is not theirs to overwrite either.
            if (task.id() != null && repository.findById(task.id()).filter(stored -> !taskInbox.sees(stored, caller)).isPresent()) {
                throw new TaskNotFoundException(task.id());
            }
            return repository.save(task);
        }

        @Override
        public List<FormExecution> findAll() {
            return repository.findAll().stream().filter(task -> taskInbox.sees(task, caller)).toList();
        }

        @Override
        public void deleteAllById(List<String> ids) {
            repository.deleteAllById(ids.stream().filter(id -> findById(id).isPresent()).toList());
        }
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
