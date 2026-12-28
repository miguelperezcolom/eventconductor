package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.services.TaskAuthorization;
import io.mateu.workflow.application.services.TaskCallers;
import io.mateu.workflow.application.services.TaskInbox;
import io.mateu.workflow.application.usecases.claimtask.ClaimTaskUseCase;
import io.mateu.workflow.application.usecases.completetask.CompleteTaskUseCase;
import io.mateu.workflow.application.usecases.releasetask.ReleaseTaskUseCase;
import io.mateu.workflow.domain.FormExecution;
import org.springframework.cloud.stream.function.StreamOperations;

import java.util.List;

/** The console pages that change a task, as a test presses their buttons. */
public record TaskPages(FormExecutionRepository tasks, FormRepository forms, StreamOperations stream,
                        CompleteTaskUseCase complete, TaskAuthorization authorization, TaskCallers callers,
                        ClaimTaskUseCase claim, ReleaseTaskUseCase release, TaskInbox inbox) {

    private Task page(String taskId) {
        var page = new Task(tasks, forms, stream, complete, authorization, callers, claim, release, null);
        page._taskId = taskId;
        return page;
    }

    private TasksV2 inboxPage() {
        return new TasksV2(null, forms, complete, authorization, stream, inbox, callers, claim, null);
    }

    public void completeOnItsPage(String taskId, HttpRequest request) {
        page(taskId).handleAction("complete", request);
    }

    public void claimOnItsPage(String taskId, HttpRequest request) {
        page(taskId).handleAction("claim", request);
    }

    public void releaseOnItsPage(String taskId, HttpRequest request) {
        page(taskId).handleAction("release", request);
    }

    public void completeInTheInbox(String taskId, HttpRequest request) {
        inboxPage().handleAction(TasksV2.COMPLETE + taskId, request);
    }

    public void claimInTheInbox(String taskId, HttpRequest request) {
        inboxPage().handleAction(TasksV2.CLAIM + taskId, request);
    }

    public void saveRecord(FormExecution task) {
        new FormExecutions(tasks, inbox, callers).store().save(task);
    }

    public void deleteRecord(String taskId) {
        new FormExecutions(tasks, inbox, callers).store().deleteAllById(List.of(taskId));
    }
}
