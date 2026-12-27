package io.mateu.workflow.infra.out.classpath;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.DefinitionFileFormat;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.infra.in.startup.StartupDefinitionImport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.List;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * Imports workflow definitions from every {@code workflows/} directory on the classpath (see
 * {@link ClasspathDefinitionFiles}, which also says which copy wins when an id is in two of them) into the JPA repository at startup.
 * Active only when workflow.persistence=jpa. A {@link StartupDefinitionImport}: done before the web server
 * accepts requests (@Order(0): after the task-contract imports, before the directory import).
 * Definitions already present in the DB are skipped (idempotent), but for the sensitive variables their file declares
 * and the stored one does not, which are added to it ({@link #protecting}).
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
@Order(0)
@Slf4j
public class ClasspathWorkflowDefinitionImporter implements StartupDefinitionImport {

    private static final ObjectMapper YAML_MAPPER = new YAMLMapper();
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    final WorkflowDefinitionRepository workflowDefinitionRepository;
    final WorkflowDefinitionValidator workflowDefinitionValidator;
    final io.mateu.workflow.application.services.TaskReferenceResolver taskReferenceResolver;

    @Override
    public void importDefinitions() {
        try {
            // Every workflows/ directory on the classpath; the same id in two of them: the first on
            // the classpath wins (ClasspathDefinitionFiles).
            var firstWins = new ClasspathDefinitionFiles.FirstWins();
            for (var file : ClasspathDefinitionFiles.scan()) {
                try {
                    String filename = file.filename();
                    byte[] bytes = file.bytes();
                    // .ec content may be JSON or YAML; sniff to pick the parser.
                    boolean yaml = DefinitionFileFormat.isYaml(filename, bytes);
                    // The document as written, before binding drops whatever the record has no field
                    // for — the only moment a misspelled key can still be seen. See validateSource.
                    workflowDefinitionValidator.validateSource(
                            (yaml ? YAML_MAPPER : JSON_MAPPER).readTree(bytes), file.location());
                    WorkflowDefinition def = yaml
                            ? YAML_MAPPER.readValue(bytes, WorkflowDefinition.class)
                            : pojoFromJson(new String(bytes, java.nio.charset.StandardCharsets.UTF_8), WorkflowDefinition.class);
                    if (!firstWins.claim(def.id(), file)) {
                        continue;
                    }
                    var stored = workflowDefinitionRepository.findById(def.id());
                    if (stored.isPresent()) {
                        restoreLostRequirements(protecting(stored.get(), def, file.location()), def);
                        log.info("Workflow definition '{}' already in DB, skipping classpath import", def.id());
                        continue;
                    }
                    if (def.steps() != null) {
                        final String defId = def.id();
                        List<Step> stepsWithId = def.steps().stream()
                                .map(s -> s.withWorkflowDefinitionId(defId))
                                .toList();
                        def = new WorkflowDefinition(
                                def.id(), def.name(), def.version(), def.description(),
                                def.limitConcurrentExecutions(),
                                def.maxConcurrentExecutions(), def.enqueueOnLimit(),
                                def.cronExpression(), def.defaultMaxStepExecutions(), stepsWithId)
                                .withMaxSteps(def.maxSteps())
                                .withLayout(def.layout())
                                .withProcessLock(def.processLock())
                                .withSyncInvocation(def.syncInvocation())
                                .withSchedules(def.schedules())
                                .withTriggers(def.triggers())
                                .withTags(def.tags())
                                .withRetention(def.retention())
                                .withSearchAttributes(def.searchAttributes())
                                .withSensitiveVariables(def.sensitiveVariables())
                                .withUpdates(def.updates())
                                .withStartPolicy(def.startPolicy())
                                .withBusinessKeyPolicy(def.businessKeyPolicy())

                                .withGroups(def.groups())
                                .withNamespace(def.namespace())
                                .withRequirements(def.requiredScopes(), def.requiredRoles())
                                // The narrower constructor above declares ACTIVE: keep what the file says.
                                .withDeclaredStatus(def.declaredStatus());
                    }
                    workflowDefinitionRepository.save(taskReferenceResolver.resolve(def));
                    log.info("Imported workflow definition '{}' from {}", def.id(), file.location());
                } catch (Exception e) {
                    log.error("Failed to import workflow definition from {}", file.location(), e);
                }
            }
        } catch (IOException e) {
            log.warn("No workflow definitions found at classpath:/workflows/ — directory may not exist");
        }
    }

    /**
     * Stores, as a new version, the stored definition with the sensitive variables that its file declares and it does
     * not; nothing when none is missing. The rest of the stored one stays as it is.
     *
     * <p>Only ever adds: what the stored one protects stays protected. So the nodes of a rolling deployment, with
     * different files, do not take the definition back and forth, and several that start at once store the same. What
     * a step of the file declares with {@code sensitiveOutputs} is added by name, since the stored steps may be
     * others. A definition that a directory, Git or the deployment API manages is theirs to change: it is only said.
     *
     * @return the definition as it is stored now
     */
    private WorkflowDefinition protecting(WorkflowDefinition stored, WorkflowDefinition fromFile, String location) {
        var missing = notCovered(fromFile.sensitiveVariablePatterns(), stored.sensitiveVariablePatterns());
        if (missing.isEmpty()) {
            return stored;
        }
        var owners = registry == null ? java.util.Set.<String>of() : registry.sourcesHolding("workflow", stored.id());
        if (!owners.isEmpty()) {
            log.warn("The classpath file {} declares the sensitive variables {} of workflow definition '{}', which another"
                    + " source manages and does not declare them: they are NOT protected until it does", location,
                    missing, stored.id());
            return stored;
        }
        var all = new java.util.ArrayList<>(stored.sensitiveVariables() == null ? List.<String>of() : stored.sensitiveVariables());
        all.addAll(missing);
        var protecting = stored.withSensitiveVariables(all);
        try {
            protecting.checkInvariants();
        } catch (RuntimeException e) {
            log.error("Workflow definition '{}' is stored without the sensitive variables {} its classpath file {} declares,"
                    + " and the stored one cannot take them: they are NOT protected until the definition is deployed"
                    + " again. {}", stored.id(), missing, location, e.getMessage());
            return stored;
        }
        log.warn("Workflow definition '{}' is stored without the sensitive variables {} its classpath file {} declares:"
                + " storing a new version that adds them and changes nothing else. Processes already running keep the"
                + " version they started with", stored.id(), missing, location);
        workflowDefinitionRepository.save(protecting);
        return protecting;
    }

    /** The patterns that no pattern of {@code by} already covers; a glob, only by itself or by one covering everything. */
    private static List<String> notCovered(List<String> patterns, List<String> by) {
        var names = io.mateu.workflow.crypto.SensitiveNames.of(by);
        return patterns.stream().filter(pattern -> !by.contains(pattern) && !by.contains("*")
                && (pattern.contains("*") || pattern.contains("?") || !names.test(pattern))).toList();
    }

    /** Which source manages a definition; absent in an instance built by hand. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.webhook.ImportedDefinitionsRegistry registry;

    /**
     * Up to 2.52.0 this import dropped a definition's {@code requiredScopes}/{@code requiredRoles} (and JPA could
     * not store them), so a definition imported then is stored open although its file restricts it — and since an
     * existing definition is never re-imported, it would stay open. When the stored definition requires nothing
     * and its file requires something, the file's requirements are restored: only ever adding a restriction the
     * file declares, never removing one.
     */
    private void restoreLostRequirements(WorkflowDefinition stored, WorkflowDefinition fromFile) {
        boolean storedOpen = (stored.requiredScopes() == null || stored.requiredScopes().isEmpty())
                && (stored.requiredRoles() == null || stored.requiredRoles().isEmpty());
        boolean fileRestricts = (fromFile.requiredScopes() != null && !fromFile.requiredScopes().isEmpty())
                || (fromFile.requiredRoles() != null && !fromFile.requiredRoles().isEmpty());
        if (!storedOpen || !fileRestricts) return;
        log.warn("Workflow definition '{}' is stored without the requiredScopes {} / requiredRoles {} its classpath"
                        + " file declares (lost by an import before 2.53): restoring them",
                stored.id(), fromFile.requiredScopes(), fromFile.requiredRoles());
        workflowDefinitionRepository.save(stored.withRequirements(fromFile.requiredScopes(), fromFile.requiredRoles()));
    }
}
