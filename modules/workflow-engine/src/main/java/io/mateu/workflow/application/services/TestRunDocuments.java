package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.ProcessSnapshotReader;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.TestRunIds;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The document an IDE test run executes, found by the private definition id its processes carry. No repository
 * holds that id, so everything that judges a process by its definition — the namespace it is in, who may read it —
 * found nothing to judge by, and nothing means "anybody's". The document is the one frozen on the run's process.
 */
@Component
public class TestRunDocuments {

    /** Runs kept in memory: their document never changes, and a listing asks for the same ones again and again. */
    private static final int MAX_CACHED = 2_000;
    /** The most processes of test runs, newest first, a listing narrowed by namespace looks through. */
    static final int MAX_LISTED = 500;

    private final ObjectProvider<ProcessRepository> processes;
    private final ObjectProvider<ProcessSnapshotReader> snapshots;
    private final boolean enabled;

    private final Map<String, WorkflowDefinition> byRun = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, WorkflowDefinition> eldest) {
                    return size() > MAX_CACHED;
                }
            });

    public TestRunDocuments(ObjectProvider<ProcessRepository> processes, ObjectProvider<ProcessSnapshotReader> snapshots,
                            @Value("${workflow.test-runs.enabled:false}") boolean enabled) {
        this.processes = processes;
        this.snapshots = snapshots;
        this.enabled = enabled;
    }

    /**
     * The document behind a test run's definition id — also a child's of one of its inline bodies, which is
     * written in it — or empty when the id is no test run's, or its process is gone.
     */
    public Optional<WorkflowDefinition> of(String definitionId) {
        var runId = TestRunIds.runIdOf(definitionId);
        if (runId == null) return Optional.empty();
        var known = byRun.get(runId);
        if (known == null) {
            var repository = processes.getIfAvailable();
            var reader = snapshots.getIfAvailable();
            if (repository == null || reader == null) return Optional.empty();
            var process = repository.findById(runId).filter(Process::isTestRun).orElse(null);
            if (process == null || process.getWorkflowDefinitionJson() == null) return Optional.empty();
            known = reader.read(process.getWorkflowDefinitionJson());
            byRun.put(runId, known);
        }
        return Optional.of(known);
    }

    /** The definition ids the latest test runs' processes carry, for a listing to be narrowed to; none when they are off. */
    public List<String> recentDefinitionIds() {
        var repository = enabled ? processes.getIfAvailable() : null;
        return repository == null ? List.of() : repository.findTestRunDefinitionIds(MAX_LISTED).stream()
                .filter(TestRunIds::isTestRun).distinct().toList();
    }
}
