package io.mateu.workflow.application.usecases.directoryimport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.DefinitionFileFormat;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.aggregates.WorkflowStatus;
import io.mateu.workflow.imports.DerivedIds;
import io.mateu.workflow.infra.config.DirectoryImportProperties;
import io.mateu.workflow.webhook.ImportedDefinitionsRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Imports workflow definitions from directories on the local filesystem.
 *
 * <p>It is also where importing a directory <em>lives</em>: the git import is a clone followed by
 * exactly this, and calls {@link #importFrom} to do it. Reading a definition off disk, deciding
 * whether it is one, reconciling it with the row already there and pruning what has gone are the
 * same questions whether the directory arrived by clone, by volume mount or by being checked out
 * next to the app.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ImportWorkflowDefinitionsFromDirectoryUseCase {

    /** Registry namespace so workflows, forms and rules can share one provenance store. */
    static final String NAMESPACE = "workflow";

    final DirectoryImportProperties directoryImportProperties;
    final WorkflowDefinitionRepository workflowDefinitionRepository;
    final ImportedDefinitionsRegistry importedDefinitionsRegistry;
    final WorkflowDefinitionValidator workflowDefinitionValidator;
    final io.mateu.workflow.application.services.TaskReferenceResolver taskReferenceResolver;
    final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private static final YAMLMapper YAML_MAPPER = new YAMLMapper();

    /**
     * Imports the {@code cron.yaml} files found beside the definitions. Null only where a caller built
     * this use case by hand without one (tests of the definition import alone): cron files are then
     * left alone.
     */
    private io.mateu.workflow.application.services.CronScheduleImporter cronScheduleImporter;

    /** What to say of a definition in a sharded fleet; absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.ShardingNotices shardingNotices;

    /** Imports the {@code events.yaml} files found beside the definitions; null as for the cron importer. */
    private io.mateu.workflow.application.services.EventTriggerImporter eventTriggerImporter;

    public ImportWorkflowDefinitionsFromDirectoryUseCase(DirectoryImportProperties directoryImportProperties,
                                                         WorkflowDefinitionRepository workflowDefinitionRepository,
                                                         ImportedDefinitionsRegistry importedDefinitionsRegistry,
                                                         WorkflowDefinitionValidator workflowDefinitionValidator,
                                                         io.mateu.workflow.application.services.TaskReferenceResolver taskReferenceResolver,
                                                         io.mateu.workflow.application.services.CronScheduleImporter cronScheduleImporter) {
        this(directoryImportProperties, workflowDefinitionRepository, importedDefinitionsRegistry,
                workflowDefinitionValidator, taskReferenceResolver);
        this.cronScheduleImporter = cronScheduleImporter;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ImportWorkflowDefinitionsFromDirectoryUseCase(DirectoryImportProperties directoryImportProperties,
                                                         WorkflowDefinitionRepository workflowDefinitionRepository,
                                                         ImportedDefinitionsRegistry importedDefinitionsRegistry,
                                                         WorkflowDefinitionValidator workflowDefinitionValidator,
                                                         io.mateu.workflow.application.services.TaskReferenceResolver taskReferenceResolver,
                                                         io.mateu.workflow.application.services.CronScheduleImporter cronScheduleImporter,
                                                         io.mateu.workflow.application.services.EventTriggerImporter eventTriggerImporter) {
        this(directoryImportProperties, workflowDefinitionRepository, importedDefinitionsRegistry,
                workflowDefinitionValidator, taskReferenceResolver, cronScheduleImporter);
        this.eventTriggerImporter = eventTriggerImporter;
    }

    /** Re-imports every configured directory. */
    public ImportWorkflowDefinitionsResult handle() {
        return handle(directoryImportProperties.getDirectories());
    }

    /** Re-imports the given directories. */
    public ImportWorkflowDefinitionsResult handle(List<String> directories) {
        var imported = new ArrayList<String>();
        var errors = new ArrayList<String>();
        var pruned = new ArrayList<String>();

        for (var directory : directories) {
            try {
                var root = Path.of(directory).toAbsolutePath().normalize();
                if (!Files.isDirectory(root)) {
                    throw new IOException("not a directory");
                }
                // The key is the absolute path, so two apps pointed at different directories prune
                // independently and a relative path written two ways is still one source.
                importFrom(root, root.toString(), imported, errors, pruned);
            } catch (Exception e) {
                log.error("Failed to import from directory {}: {}", directory, e.getMessage(), e);
                errors.add("Directory " + directory + ": " + e.getMessage());
            }
        }

        return new ImportWorkflowDefinitionsResult(imported, errors, pruned);
    }

    /**
     * Imports every definition under {@code root} and prunes what this source imported before and
     * no longer has. {@code pruneKey} identifies the source in the provenance registry — a
     * repository url for a clone, the directory itself for a directory.
     */
    public void importFrom(Path root, String pruneKey, List<String> imported, List<String> errors,
                           List<String> pruned) throws IOException {
        // Every id this import produced. All of them are stable now — declared in the file, or
        // derived from its path — so all of them participate in pruning.
        var importedIds = new LinkedHashSet<String>();
        var heldBefore = importedDefinitionsRegistry.idsFor(NAMESPACE, pruneKey);
        int errorsBefore = errors.size();
        scanAndImport(root, imported, errors, importedIds);
        int failed = errors.size() - errorsBefore;
        reactivateReturningDefinitions(pruneKey, heldBefore, importedIds);
        var wouldArchive = new LinkedHashSet<>(importedDefinitionsRegistry.idsFor(NAMESPACE, pruneKey));
        wouldArchive.removeAll(importedIds);
        if (failed > 0 && !wouldArchive.isEmpty()) {
            // A file that failed to import says nothing about which definition it holds, so its id is
            // missing from importedIds and pruning would archive a definition that is still in the
            // source — a typo pushed to git taking a running workflow out of service. Nothing is
            // archived while the source has files that failed; the next clean import prunes as usual.
            keepPreviouslyImported(pruneKey, importedIds);
            errors.add("Pruning skipped for " + io.mateu.workflow.webhook.UrlSanitizer.sanitize(pruneKey) + ": "
                    + failed + " file(s) could not be imported, so no definition was archived (" + wouldArchive.size()
                    + " would have been). Fix them and import again.");
        } else {
            pruneRemovedDefinitions(pruneKey, importedIds, pruned);
        }
        // After the definitions, so the schedules and triggers can be checked against what this import just added.
        importCronFiles(root, pruneKey, errors);
        importEventFiles(root, pruneKey, errors);
    }

    /**
     * {@link #importFrom} for a source that used to be recorded under another key — a git source keyed
     * by its raw URL, credentials included, before the key was sanitized. What the old key recorded is
     * carried over to the new one, so a definition removed meanwhile is still pruned and a pause still
     * applies, and the old key's rows are then emptied, so nothing is recorded (or fires) twice and the
     * credentials stop being stored. Idempotent: once the old key holds nothing, it is a no-op lookup.
     */
    public void importFrom(Path root, String pruneKey, String formerKey, List<String> imported, List<String> errors,
                           List<String> pruned) throws IOException {
        if (formerKey == null || formerKey.equals(pruneKey)) {
            importFrom(root, pruneKey, imported, errors, pruned);
            return;
        }
        importedDefinitionsRegistry.moveSource(NAMESPACE, formerKey, pruneKey);
        importFrom(root, pruneKey, imported, errors, pruned);
        // After the import, so the schedules and triggers already exist under the new key when the
        // old key's copies go: their pauses are kept rather than reconciled away as orphans.
        if (cronScheduleImporter != null) {
            cronScheduleImporter.importSource(formerKey, List.of());
        }
        if (eventTriggerImporter != null) {
            eventTriggerImporter.importSource(formerKey, List.of());
        }
    }

    /**
     * Makes the {@code events.yaml} files under {@code root} the event triggers of this source, replacing
     * what its previous import recorded — none found clears them, so deleting the file stops them.
     */
    void importEventFiles(Path root, String sourceKey, List<String> errors) throws IOException {
        if (eventTriggerImporter == null) {
            return;
        }
        var files = new ArrayList<io.mateu.workflow.application.services.EventTriggerImporter.EventFile>();
        try (var stream = io.mateu.workflow.imports.ImportFiles.walk(root)) {
            for (var file : stream
                    .filter(f -> io.mateu.workflow.analysis.EventTriggerRules.isEventFileName(f.toString()))
                    .sorted().toList()) {
                try {
                    files.add(new io.mateu.workflow.application.services.EventTriggerImporter.EventFile(
                            root.relativize(file).toString(), io.mateu.workflow.imports.ImportFiles.read(file)));
                } catch (IOException e) {
                    errors.add("File " + root.relativize(file) + ": " + e.getMessage());
                    // Not left out: a missing file would clear the source's entries and their pauses.
                    files.add(new io.mateu.workflow.application.services.EventTriggerImporter.EventFile(
                            root.relativize(file).toString(), null));
                }
            }
        }
        errors.addAll(eventTriggerImporter.importSource(sourceKey, files).errors());
    }

    /**
     * Makes the {@code cron.yaml} files under {@code root} the schedules of this source, replacing
     * what its previous import recorded — none found clears them, so deleting the file stops them.
     */
    void importCronFiles(Path root, String sourceKey, List<String> errors) throws IOException {
        if (cronScheduleImporter == null) {
            return;
        }
        var files = new ArrayList<io.mateu.workflow.application.services.CronScheduleImporter.CronFile>();
        try (var stream = io.mateu.workflow.imports.ImportFiles.walk(root)) {
            for (var file : stream
                    .filter(f -> io.mateu.workflow.analysis.ScheduleRules.isCronFileName(f.toString()))
                    .sorted().toList()) {
                try {
                    files.add(new io.mateu.workflow.application.services.CronScheduleImporter.CronFile(
                            root.relativize(file).toString(), io.mateu.workflow.imports.ImportFiles.read(file)));
                } catch (IOException e) {
                    errors.add("File " + root.relativize(file) + ": " + e.getMessage());
                    // Not left out: a missing file would clear the source's entries and their pauses.
                    files.add(new io.mateu.workflow.application.services.CronScheduleImporter.CronFile(
                            root.relativize(file).toString(), null));
                }
            }
        }
        errors.addAll(cronScheduleImporter.importSource(sourceKey, files).errors());
    }

    private static boolean isDefinitionFile(Path path) {
        return DefinitionFileFormat.isDefinitionFileName(path.toString());
    }

    public void scanAndImport(Path repoRoot, List<String> imported, List<String> errors,
                               Set<String> importedIds) throws IOException {
        var declaredIds = DerivedIds.declaredUnder(repoRoot,
                ImportWorkflowDefinitionsFromDirectoryUseCase::isDefinitionFile, this::readTree);
        // In a fixed order, and never two files for one id: see DerivedIds.
        var files = DerivedIds.filesUnder(repoRoot, ImportWorkflowDefinitionsFromDirectoryUseCase::isDefinitionFile);
        var declaredTwice = DerivedIds.declaredTwice(repoRoot, files, this::readTree,
                ImportWorkflowDefinitionsFromDirectoryUseCase::isWorkflowDocument);
        for (var file : files) {
            try {
                if (declaredTwice.containsKey(file)) {
                    throw new IllegalStateException(declaredTwice.get(file));
                }
                importDefinitionFile(file, repoRoot, imported, importedIds, declaredIds);
            } catch (Exception e) {
                log.warn("Skipping {}: {}", file, e.getMessage());
                errors.add("File " + repoRoot.relativize(file) + ": " + e.getMessage());
            }
        }
    }

    /** What the scan imports: a document with a {@code name} and {@code steps}. */
    private static boolean isWorkflowDocument(JsonNode node) {
        return node != null && node.has("name") && node.has("steps");
    }

    /**
     * Whether a file that is not a workflow document was nevertheless meant as one — so that leaving it out is
     * an error, not a silence. The scan reads every {@code .json} and {@code .yaml} under the root, and a
     * repository holds many that are no workflow (a form, a rule, a {@code package.json}): those are skipped.
     * But a file that says what it is in its name ({@code .ec}, {@code .ec.yaml}, {@code .workflow.yaml}), or
     * whose {@code steps} are workflow steps, is a definition with a misspelled {@code name}, a missing
     * {@code steps} or nothing in it at all; skipped silently, its definition looked removed from the source
     * and the prune archived it.
     */
    private static boolean isMeantAsAWorkflow(Path file, JsonNode node) {
        var name = file.getFileName().toString().toLowerCase();
        if (name.endsWith(DefinitionFileFormat.EC_EXTENSION)
                || DefinitionFileFormat.YAML_WORKFLOW_SUFFIXES.stream().anyMatch(name::endsWith)) {
            return true;
        }
        var steps = node == null ? null : node.get("steps");
        if (steps == null || !steps.isArray()) {
            return false;
        }
        for (var step : steps) {
            var type = step.path("type").asText("");
            if (java.util.Arrays.stream(io.mateu.workflow.domain.aggregates.StepType.values())
                    .anyMatch(known -> known.name().equals(type))) {
                return true;
            }
        }
        return false;
    }

    /** .ec content may be JSON or YAML; sniff to pick the parser (.json/.yaml decide by extension). */
    private JsonNode readTree(Path file) throws IOException {
        var bytes = io.mateu.workflow.imports.ImportFiles.read(file);
        return DefinitionFileFormat.isYaml(file.toString(), bytes)
                ? YAML_MAPPER.readTree(bytes)
                : objectMapper.readTree(bytes);
    }

    private void importDefinitionFile(Path file, Path repoRoot, List<String> imported,
                                      Set<String> importedIds, Set<String> declaredIds) throws IOException {
        String fileName = file.toString();
        var node = readTree(file);

        // Quick pre-check: must have both "name" and "steps" to be a workflow definition at all.
        if (!isWorkflowDocument(node)) {
            if (isMeantAsAWorkflow(file, node)) {
                throw new IllegalStateException("it is not a workflow definition: it has no "
                        + (node == null || !node.has("name") ? "'name'" : "'steps'")
                        + " — a definition needs a name and steps");
            }
            return;
        }

        var definition = importDocument(node, fileName, () -> {
            var derivedId = DerivedIds.forFile(repoRoot, file);
            DerivedIds.refuseIfTaken(derivedId, declaredIds, importedIds);
            return derivedId;
        });
        // Every definition is prune-tracked now. It used to be only those with an explicit id,
        // because a generated one changed on every import and could not be reconciled with anything
        // — which is the same reason they piled up.
        importedIds.add(definition.id());
        log.info("Imported workflow definition '{}' (id={}) from {}",
                definition.name(), definition.id(), repoRoot.relativize(file));
        imported.add(definition.name() + " [" + definition.id() + "]");
    }

    /**
     * Imports one workflow document — what a definition file holds, already parsed — exactly as a
     * directory or git import does: legacy lifecycle fields, source validation (unknown keys), binding,
     * an id when the document declares none, the file's status as a declaration over the row's runtime
     * state, task-contract pinning and connector expansion, then the repository's own validation and
     * versioning on save. The deployment API ({@code PUT /workflow/api/definitions/{id}}) calls it too,
     * so a definition deployed over HTTP is checked and versioned the same way as one read off disk.
     *
     * @param node       the document; changed in place by the legacy adoption
     * @param sourceName names the document in messages (a file path, or "deployment of X")
     * @param idIfMissing supplies the id when the document declares none
     * @return the definition as saved (re-read, so its version is the engine-assigned one)
     */
    public WorkflowDefinition importDocument(JsonNode node, String sourceName,
                                             java.util.function.Supplier<String> idIfMissing) {
        var definition = prepareDocument(node, sourceName, idIfMissing);
        // Validation is delegated to WorkflowDefinitionValidator (called inside repository.save()).
        // Any violation will throw WorkflowDefinitionValidationException, caught by the caller.
        workflowDefinitionRepository.save(definition);
        if (shardingNotices != null) {
            shardingNotices.imported(definition);
        }
        return workflowDefinitionRepository.findById(definition.id()).orElse(definition);
    }

    /**
     * What {@link #importDocument} would store, checked by everything it is checked by, and stored nowhere: for
     * whoever wants to know whether a document would be accepted.
     *
     * @throws RuntimeException what the import would refuse it with
     */
    public WorkflowDefinition checkDocument(JsonNode node, String sourceName,
                                            java.util.function.Supplier<String> idIfMissing) {
        var definition = prepareDocument(node, sourceName, idIfMissing);
        workflowDefinitionValidator.validate(definition);
        return definition;
    }

    private WorkflowDefinition prepareDocument(JsonNode node, String sourceName,
                                               java.util.function.Supplier<String> idIfMissing) {
        String fileName = sourceName;
        adoptLegacyLifecycleFields(node, fileName);

        // The document, before it is bound to the record. This is the only place a key the record
        // does not have is still visible: bind first and Jackson has already dropped it, which is
        // how `"retires": 3` used to import as a step with no retries and no complaint. Runs after
        // the legacy adoption above so a file written in the older spellings still validates.
        workflowDefinitionValidator.validateSource(node, fileName);

        WorkflowDefinition definition;
        try {
            definition = objectMapper.treeToValue(node, WorkflowDefinition.class);
        } catch (IOException e) {
            throw new IllegalArgumentException(sourceName + ": " + e.getMessage(), e);
        }

        boolean hadExplicitId = definition.id() != null && !definition.id().isBlank();

        // Assign an id if missing (the schema marks it as optional), derived from the file's path so
        // that the next import of the same file finds the same definition instead of adding one.
        if (!hadExplicitId) {
            var derivedId = idIfMissing.get();
            definition = new WorkflowDefinition(
                    derivedId,
                    definition.name(),
                    definition.version(),
                    definition.description(),
                    definition.limitConcurrentExecutions(),
                    definition.maxConcurrentExecutions(),
                    definition.enqueueOnLimit(),
                    definition.cronExpression(),
                    definition.defaultMaxStepExecutions(),
                    definition.steps()
            ).withMaxSteps(definition.maxSteps())
                    .withLayout(definition.layout())
                    .withProcessLock(definition.processLock())
                    .withSyncInvocation(definition.syncInvocation())
                    .withSchedules(definition.schedules())
                    .withTriggers(definition.triggers())
                    .withTags(definition.tags())
                    .withRetention(definition.retention())
                    .withSearchAttributes(definition.searchAttributes())
                    .withSensitiveVariables(definition.sensitiveVariables())
                    .withUpdates(definition.updates())
                    .withStartPolicy(definition.startPolicy())
                    .withBusinessKeyPolicy(definition.businessKeyPolicy())

                    .withGroups(definition.groups())
                    .withNamespace(definition.namespace())
                    .withRequirements(definition.requiredScopes(), definition.requiredRoles())
                    // The narrower constructor above declares ACTIVE: keep what the file says.
                    .withDeclaredStatus(definition.declaredStatus());
        }

        // What the file says about being disabled or archived is a declaration, not a runtime
        // flag: it belongs to whoever writes the workflow, and it is a floor the runtime cannot
        // lift. The runtime flags belong to whoever operates it, so they are taken from the row
        // that is already there — overwriting them, which is what this used to do, meant every
        // import silently put back into service anything an operator had taken out.
        definition = asDeclaration(definition);
        var existing = workflowDefinitionRepository.findById(definition.id());
        if (existing.isPresent()) {
            definition = definition.withRuntimeStateOf(existing.get());
        }

        // Pin each ACTION step's task reference to a concrete contract version (and default its
        // topic) before saving, so an imported definition never changes contract without an edit.
        return taskReferenceResolver.resolve(definition);
    }

    /**
     * Reads the older ways a file could say it is not to run — the `disabled` and `archived`
     * booleans — and leaves a single `status` behind.
     *
     * <p>They said between them what one word says: four combinations for three meanings, with
     * "is an archived workflow also disabled?" answered in prose. Files written against them keep
     * working, and the value they meant survives; the field they used does not.
     *
     * <p>A legacy DRAFT or ACTIVE `status`, which an older graph editor wrote and the engine never
     * had, means nothing and is dropped — the values that did mean something, DISABLED and
     * ARCHIVED, are now what this field is for.
     */
    public static void adoptLegacyLifecycleFields(JsonNode node, String fileName) {
        if (!(node instanceof ObjectNode object)) {
            return;
        }
        var declared = object.hasNonNull("status") ? object.get("status").asText("") : null;
        var disabled = object.path("disabled").asBoolean(false);
        var archived = object.path("archived").asBoolean(false);
        if (!object.has("disabled") && !object.has("archived")
                && (declared == null || WorkflowStatus.of(declared, false, false).name().equalsIgnoreCase(declared))) {
            return;   // nothing legacy about it
        }
        object.remove("disabled");
        object.remove("archived");
        var status = WorkflowStatus.of(declared, disabled, archived);
        object.put("status", status.name());
        log.info("{} uses the older lifecycle fields (status={}, disabled={}, archived={}); read as"
                + " status {}. Re-save it from the editor to write it directly.",
                fileName, declared, disabled, archived, status);
    }

    /**
     * Moves what the file declared — {@code disabled}, {@code archived} — out of the runtime flags
     * and into the declaration, leaving the runtime ones clear for the caller to fill from the
     * existing row.
     */
    private static WorkflowDefinition asDeclaration(WorkflowDefinition fromFile) {
        return new WorkflowDefinition(
                fromFile.id(), fromFile.name(), fromFile.version(), fromFile.description(),
                fromFile.limitConcurrentExecutions(), fromFile.maxConcurrentExecutions(),
                fromFile.enqueueOnLimit(), fromFile.cronExpression(),
                fromFile.defaultMaxStepExecutions(), fromFile.steps(),
                false, fromFile.declaredStatus(), WorkflowStatus.ACTIVE)
                .withMaxSteps(fromFile.maxSteps())
                .withLayout(fromFile.layout())
                .withProcessLock(fromFile.processLock())
                .withSyncInvocation(fromFile.syncInvocation())
                .withSchedules(fromFile.schedules())
                .withTriggers(fromFile.triggers())
                .withTags(fromFile.tags())
                .withRetention(fromFile.retention())
                .withSearchAttributes(fromFile.searchAttributes())
                .withSensitiveVariables(fromFile.sensitiveVariables())
                .withUpdates(fromFile.updates())
                .withStartPolicy(fromFile.startPolicy())
                .withBusinessKeyPolicy(fromFile.businessKeyPolicy())

                .withGroups(fromFile.groups())
                .withNamespace(fromFile.namespace())
                .withRequirements(fromFile.requiredScopes(), fromFile.requiredRoles());
    }

    /**
     * Archives definitions previously imported from this source that are no longer present
     * (removed or renamed). Scoped by the registry to imported definitions, so classpath and
     * hand-authored definitions are never touched. Archive (not delete) keeps it
     * reversible and never fights the "cannot delete an ACTIVE definition" guard.
     */
    public void pruneRemovedDefinitions(String repositoryUrl, Set<String> importedIds, List<String> pruned) {
        var previous = importedDefinitionsRegistry.idsFor(NAMESPACE, repositoryUrl);
        for (var id : previous) {
            if (importedIds.contains(id)) {
                continue;
            }
            workflowDefinitionRepository.findById(id).ifPresent(def -> {
                if (!def.archived()) {
                    workflowDefinitionRepository.save(def.withArchived(true));
                    log.info("Pruned (archived) workflow definition '{}' (id={}) — no longer in {}",
                            def.name(), id, repositoryUrl);
                    pruned.add(def.name() + " [" + id + "]");
                }
            });
        }
        importedDefinitionsRegistry.replace(NAMESPACE, repositoryUrl, importedIds);
    }

    /**
     * Puts back into service a definition whose file is in the source again after pruning archived it.
     *
     * <p>Pruning archives what the source no longer has and drops it from the source's record, so a
     * definition this import brought that the source did not hold last time and that is archived
     * came back (or arrived over a row archived before): its file is the say-so, as its absence was.
     * A definition the source kept holding keeps whatever an operator set on it, archived included —
     * that runtime state is the operator's, not the import's. What the file itself declares
     * ({@code status: ARCHIVED}) is a separate floor this does not lift.
     */
    void reactivateReturningDefinitions(String pruneKey, Set<String> heldBefore, Set<String> importedIds) {
        for (var id : importedIds) {
            if (heldBefore.contains(id)) {
                continue;
            }
            workflowDefinitionRepository.findById(id).ifPresent(def -> {
                if (def.runtimeStatus() == WorkflowStatus.ARCHIVED) {
                    workflowDefinitionRepository.save(def.withArchived(false));
                    log.info("Reactivated workflow definition '{}' (id={}) — its file is back in {}",
                            def.name(), id, io.mateu.workflow.webhook.UrlSanitizer.sanitize(pruneKey));
                }
            });
        }
    }

    /** Records what this import added on top of what the source already had, archiving nothing. */
    void keepPreviouslyImported(String repositoryUrl, Set<String> importedIds) {
        var kept = new LinkedHashSet<>(importedDefinitionsRegistry.idsFor(NAMESPACE, repositoryUrl));
        kept.addAll(importedIds);
        importedDefinitionsRegistry.replace(NAMESPACE, repositoryUrl, kept);
    }

    public record ImportWorkflowDefinitionsResult(List<String> imported, List<String> errors, List<String> pruned) {}
}
