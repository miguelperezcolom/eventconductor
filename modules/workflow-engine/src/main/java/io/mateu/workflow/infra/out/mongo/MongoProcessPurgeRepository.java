package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessPurgeRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.ProcessTraceContextRepository;
import io.mateu.workflow.application.out.ResourceRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessRetention;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The retention purge in MongoDB, by the same rules as the JPA store ({@code JdbcProcessPurgeRepository}). The checks
 * and the removal run holding the process lock of every process of the tree, so nobody, on this node or another one,
 * takes one of them up again (an operator's retry) between the two. A tree in use is left for a later pass.
 */
@Repository
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@RequiredArgsConstructor
public class MongoProcessPurgeRepository implements ProcessPurgeRepository {

    final ProcessRepository processes;
    final StepExecutionRepository stepExecutions;
    final LogMessageRepository logMessages;
    final ResourceRepository resources;
    final ProcessTraceContextRepository traceContexts;
    final MongoInvocationRepository invocations;
    final MongoLockService locks;
    final MongoProcessLockService processLocks;

    /** Optional, so a hand-built purge repository keeps compiling: the updates of a purged process go with it. */
    io.mateu.workflow.application.out.ProcessUpdateRepository updates;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUpdates(io.mateu.workflow.application.out.ProcessUpdateRepository updates) {
        this.updates = updates;
    }

    /** Optional too: the AI usage ledger rows of a purged process go with it. */
    io.mateu.workflow.application.out.AiUsageRepository aiUsage;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAiUsage(io.mateu.workflow.application.out.AiUsageRepository aiUsage) {
        this.aiUsage = aiUsage;
    }

    /** Looked at, not acted on: what cannot be opened is purged like the rest. */
    private static java.util.Optional<io.mateu.workflow.domain.aggregates.Process> look(ProcessRepository processes, String id) {
        return processes instanceof MongoProcessRepository mongo ? mongo.look(id) : processes.findById(id);
    }

    private static java.util.Optional<io.mateu.workflow.domain.aggregates.StepExecution> look(StepExecutionRepository steps, String id) {
        return steps instanceof MongoStepExecutionRepository mongo ? mongo.look(id) : steps.findById(id);
    }

    @Override
    public Set<String> knownWorkflowDefinitionIds() {
        var ids = new LinkedHashSet<String>();
        processes.findAll().forEach(p -> {
            if (p.getWorkflowDefinitionId() != null) {
                ids.add(p.getWorkflowDefinitionId());
            }
        });
        return ids;
    }

    @Override
    public List<PurgeCandidate> findRoots(String workflowDefinitionId, ProcessStatus status,
                                          LocalDateTime finishedBefore, PurgeCandidate after, int limit) {
        Comparator<PurgeCandidate> order = Comparator.comparing(PurgeCandidate::finished).thenComparing(PurgeCandidate::id);
        return processes.findAll().stream()
                .filter(p -> workflowDefinitionId.equals(p.getWorkflowDefinitionId()) && status == p.getStatus())
                .filter(p -> p.getFinished() != null && p.getFinished().isBefore(finishedBefore))
                .filter(this::isRoot)
                .map(MongoProcessPurgeRepository::candidate)
                .filter(c -> after == null || order.compare(c, after) > 0)
                .sorted(order)
                .limit(limit)
                .toList();
    }

    @Override
    public List<PurgeCandidate> findChildren(Collection<String> processIds) {
        var parents = new HashSet<>(processIds);
        return processes.findAll().stream()
                .filter(p -> p.getParentStepExecutionId() != null)
                .filter(p -> look(stepExecutions, p.getParentStepExecutionId())
                        .map(StepExecution::getProcessId).filter(parents::contains).isPresent())
                .map(MongoProcessPurgeRepository::candidate)
                .toList();
    }

    @Override
    public synchronized boolean purge(List<PurgeCandidate> tree) {
        var ids = tree.stream().map(PurgeCandidate::id).distinct().toList();
        return !ids.isEmpty() && processLocks.runIfFree(ids, () -> purgeHeld(ids));
    }

    private boolean purgeHeld(List<String> ids) {
        for (var id : ids) {
            var process = look(processes, id).orElse(null);
            if (process == null || !ProcessRetention.isTerminal(process.getStatus()) || process.getFinished() == null) {
                return false;
            }
        }
        var steps = stepExecutions.findByProcessIds(ids).values().stream().flatMap(List::stream).toList();
        if (steps.stream().anyMatch(s -> s.getStatus() != null && s.getStatus().keepsTheProcessInFlight())
                || locks.holdsOrAwaitsAny(ids)) {
            return false;
        }
        stepExecutions.deleteAllById(steps.stream().map(StepExecution::getId).toList());
        logMessages.deleteAllById(ids.stream().flatMap(id -> logMessages.findByProcessId(id).stream())
                .map(m -> m.id()).filter(Objects::nonNull).toList());
        resources.deleteAllById(ids.stream().flatMap(id -> resources.findByProcessId(id).stream())
                .map(r -> r.id()).filter(Objects::nonNull).toList());
        traceContexts.deleteAllByProcessId(ids);
        invocations.deleteByProcessIds(ids);
        if (updates != null) {
            updates.deleteByProcessIds(ids);
        }
        if (aiUsage != null) {
            aiUsage.deleteByProcessIds(ids);
        }
        processes.deleteAllById(ids);
        return true;
    }

    private boolean isRoot(Process process) {
        return process.getParentStepExecutionId() == null
                || look(stepExecutions, process.getParentStepExecutionId()).isEmpty();
    }

    private static PurgeCandidate candidate(Process process) {
        return new PurgeCandidate(process.getId(), process.getWorkflowDefinitionId(), process.getStatus(),
                process.getFinished());
    }
}
