package io.mateu.workflow.application.usecases.stepexecution.update;

import io.mateu.workflow.application.out.ResourceRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.Resource;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.input.TaskReportLimits;
import io.mateu.workflow.time.EngineClock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * Records a resource — a named link — a task attached to its process while it ran ({@code TaskResourceCreated},
 * 2.50): the process's Resources tab and {@code GET /workflow/api/processes/{id}/resources} show it. Writes its
 * own row and nothing else, so like a log line it needs no lock on the process and any node may record it.
 *
 * <p>Idempotent by resource id (a redelivered event overwrites its own row). A resource for a step execution
 * that no longer exists (purged), for a detached task (no process), or past
 * {@link TaskReportLimits#MAX_RESOURCES_PER_TASK} for its step execution is dropped with a warning rather than
 * failed: it is visibility, and parking it on a dead-letter topic would help nobody.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RegisterTaskResourceUseCase {

    final StepExecutionRepository stepExecutions;
    final ResourceRepository resources;

    public void handle(String taskExecutionId, String resourceId, String resourceType, String name, String url) {
        if (io.mateu.workflow.application.detached.DetachedTasks.isDetached(taskExecutionId)) {
            log.debug("Ignoring resource '{}' of detached task {}: it has no process", name, taskExecutionId);
            return;
        }
        try {
            TaskReportLimits.checkResource(name, url);
        } catch (InputLimits.InputRejectedException e) {
            log.warn("Ignoring a resource of task {}: {}", taskExecutionId, e.getMessage());
            return;
        }
        var execution = stepExecutions.findById(taskExecutionId).orElse(null);
        if (execution == null) {
            log.warn("Ignoring resource '{}': no step execution {}", name, taskExecutionId);
            return;
        }
        var id = resourceId == null || resourceId.isBlank() ? UUID.randomUUID().toString() : resourceId;
        var already = resources.findByProcessId(execution.getProcessId()).stream()
                .filter(r -> taskExecutionId.equals(r.getStepExecutionId()))
                .toList();
        if (already.stream().noneMatch(r -> id.equals(r.getId()))
                && already.size() >= TaskReportLimits.MAX_RESOURCES_PER_TASK) {
            log.warn("Ignoring resource '{}' of step execution {}: it already has {} resources, the limit",
                    name, taskExecutionId, already.size());
            return;
        }
        resources.save(Resource.builder()
                .id(id)
                .timestamp(EngineClock.now())
                .processId(execution.getProcessId())
                .stepExecutionId(execution.id())
                .type(resourceType == null || resourceType.isBlank() ? "link" : resourceType)
                .name(name.strip())
                .url(url.strip())
                .build());
    }
}
