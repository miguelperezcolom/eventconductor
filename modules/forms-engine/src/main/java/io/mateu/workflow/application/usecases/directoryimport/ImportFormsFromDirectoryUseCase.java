package io.mateu.workflow.application.usecases.directoryimport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.out.FormsMetrics;
import io.mateu.workflow.analysis.FormDrawing;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.imports.DerivedIds;
import io.mateu.workflow.infra.config.FormsDirectoryImportProperties;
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
 * Imports form definitions from directories on the local filesystem.
 *
 * <p>It is also where importing a directory <em>lives</em>: the git import is a clone followed by
 * exactly this, and calls {@link #importFrom} to do it. Git import reads what is committed, which
 * is right for a deployment and wrong for the loop where someone is writing a form — edit, commit,
 * restart, discover the commit was the step you forgot.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ImportFormsFromDirectoryUseCase {

    /** Registry namespace so workflows, forms and rules can share one provenance store. */
    static final String NAMESPACE = "form";

    final FormsDirectoryImportProperties directoryImportProperties;
    final FormRepository formRepository;
    final FormsMetrics formsMetrics;
    final ImportedDefinitionsRegistry importedDefinitionsRegistry;
    final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private static final YAMLMapper YAML_MAPPER = new YAMLMapper();

    /** Re-imports every configured directory. */
    public ImportFormsResult handle() {
        return handle(directoryImportProperties.getDirectories());
    }

    /** Re-imports the given directories. */
    public ImportFormsResult handle(List<String> directories) {
        var imported = new ArrayList<String>();
        var errors   = new ArrayList<String>();
        var pruned   = new ArrayList<String>();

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

        formsMetrics.formsImported(imported.size());

        return new ImportFormsResult(imported, errors, pruned);
    }

    /**
     * Imports every form under {@code root} and prunes what this source imported before and no
     * longer has. {@code pruneKey} identifies the source in the provenance registry — a repository
     * url for a clone, the directory itself for a directory.
     */
    /**
     * {@link #importFrom(Path, String, List, List, List)} for a source formerly recorded under
     * {@code formerKey} (a git URL before credentials were stripped from the key): its record moves to
     * {@code pruneKey} first, so what was removed meanwhile is still pruned.
     */
    public void importFrom(Path root, String pruneKey, String formerKey, List<String> imported, List<String> errors,
                           List<String> pruned) throws IOException {
        importedDefinitionsRegistry.moveSource(NAMESPACE, formerKey, pruneKey);
        importFrom(root, pruneKey, imported, errors, pruned);
    }

    public void importFrom(Path root, String pruneKey, List<String> imported, List<String> errors,
                           List<String> pruned) throws IOException {
        var importedIds = new LinkedHashSet<String>();
        int errorsBefore = errors.size();
        scanAndImport(root, imported, errors, importedIds);
        int failed = errors.size() - errorsBefore;
        var wouldDelete = new LinkedHashSet<>(importedDefinitionsRegistry.idsFor(NAMESPACE, pruneKey));
        wouldDelete.removeAll(importedIds);
        if (failed > 0 && !wouldDelete.isEmpty()) {
            // A file that failed to import says nothing about which form it holds, so its id is missing
            // from importedIds and pruning would delete a form that is still in the source — a typo
            // pushed to git hard-deleting it. Nothing is deleted while the source has files that failed;
            // the next clean import prunes as usual. As the workflow import does.
            keepPreviouslyImported(pruneKey, importedIds);
            errors.add("Pruning skipped for " + io.mateu.workflow.webhook.UrlSanitizer.sanitize(pruneKey) + ": "
                    + failed + " file(s) could not be imported, so no form was deleted (" + wouldDelete.size()
                    + " would have been). Fix them and import again.");
        } else {
            pruneRemovedForms(pruneKey, importedIds, pruned);
        }
    }

    /** Records what this import produced on top of what the source had, so a later clean import still prunes it. */
    void keepPreviouslyImported(String source, Set<String> importedIds) {
        var kept = new LinkedHashSet<>(importedDefinitionsRegistry.idsFor(NAMESPACE, source));
        kept.addAll(importedIds);
        importedDefinitionsRegistry.replace(NAMESPACE, source, kept);
    }

    /**
     * The files the scan picks up. A form is a {@code *.form.yaml}; {@code .ecform} is the name the IDE
     * plugins gave it before, still read — it is what the visual editor saves, and what the schema follows the user into — and it
     * was the one the scan did not look at, so a form authored that way was never imported and
     * never said why. Its workflow twin has always accepted {@code .ec} for the same reason.
     */
    private static boolean isDefinitionFile(Path path) {
        String name = path.toString();
        // A file that says it is another kind (order.ec.yaml, charge.task.yaml…) is not a form.
        if (io.mateu.workflow.analysis.EcFileKinds.declaresOtherKind(path.getFileName().toString(), io.mateu.workflow.analysis.EcFileKinds.Kind.FORM)) return false;
        if (FormDrawing.isDrawing(name)) {
            return false; // how a form looks, read with the form
        }
        return name.endsWith(".json") || name.endsWith(".yaml") || name.endsWith(".yml")
                || name.endsWith(".ecform");
    }

    public void scanAndImport(Path repoRoot, List<String> imported, List<String> errors,
                               Set<String> importedIds) throws IOException {
        var declaredIds = DerivedIds.declaredUnder(repoRoot,
                ImportFormsFromDirectoryUseCase::isDefinitionFile, this::readTree);
        // In a fixed order, and never two files for one id: see DerivedIds.
        var files = DerivedIds.filesUnder(repoRoot, ImportFormsFromDirectoryUseCase::isDefinitionFile);
        var declaredTwice = DerivedIds.declaredTwice(repoRoot, files, this::readTree,
                node -> node.has("name") && node.has("fields"));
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

    /**
     * .ecform goes to the YAML parser, which reads JSON too — the plugins register it as YAML (a
     * JSON superset) and a form saved as either parses the same way.
     */
    private com.fasterxml.jackson.databind.JsonNode readTree(Path file) throws IOException {
        var fileName = file.toString();
        return (fileName.endsWith(".yaml") || fileName.endsWith(".yml") || fileName.endsWith(".ecform"))
                ? YAML_MAPPER.readTree(io.mateu.workflow.imports.ImportFiles.read(file))
                : objectMapper.readTree(io.mateu.workflow.imports.ImportFiles.read(file));
    }

    private void importDefinitionFile(Path file, Path repoRoot, List<String> imported,
                                      Set<String> importedIds, Set<String> declaredIds) throws IOException {
        var node = readTree(file);

        // Quick pre-check: must have "name" and "fields" to be a form definition.
        if (!node.has("name") || !node.has("fields")) {
            if (FormDrawing.isForm(file.getFileName().toString())) {
                throw new IllegalStateException("its name says it is a form, and a form needs 'name' and 'fields'");
            }
            return;
        }
        if (node.has("layout")) {
            throw new IllegalStateException("a form does not say how it looks: that goes in "
                    + FormDrawing.namesFor(file.getFileName().toString()).getFirst() + ", next to it");
        }

        var form = objectMapper.treeToValue(node, Form.class);

        boolean hadExplicitId = form.id() != null && !form.id().isBlank();
        if (!hadExplicitId) {
            // Derived from the file's path, so the next import of this file updates the form it
            // created last time rather than adding another one beside it.
            var derivedId = DerivedIds.forFile(repoRoot, file);
            DerivedIds.refuseIfTaken(derivedId, declaredIds, importedIds);
            // Every component kept: the four-argument shape dropped requiredScopes/requiredRoles, which
            // opened a restricted form's tasks to anyone whenever its file declared no id.
            form = new Form(derivedId, form.name(), form.description(), form.fields(),
                    form.requiredScopes(), form.requiredRoles());
        }
        form = new Form(form.id(), form.name(), form.description(), form.fields(),
                form.requiredScopes(), form.requiredRoles(), drawingOf(file, form));

        // Validation (schema + invariants) is handled inside formRepository.save().
        formRepository.save(form);
        // Every form is prune-tracked now: a path-derived id is as reconcilable as a declared one,
        // and pruning is precisely what the old generated ids could not take part in.
        importedIds.add(form.id());
        log.info("Imported form '{}' (id={}) from {}", form.name(), form.id(), repoRoot.relativize(file));
        imported.add(form.name() + " [" + form.id() + "]");
    }

    /** The arrangement drawn in the {@code .ui.yaml} of the same name next to the form, or null without one. */
    private String drawingOf(Path file, Form form) throws IOException {
        for (var name : FormDrawing.namesFor(file.getFileName().toString())) {
            var drawing = file.resolveSibling(name);
            if (!java.nio.file.Files.isRegularFile(drawing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                var page = YAML_MAPPER.convertValue(readTree(drawing), java.util.Map.class);
                return objectMapper.writeValueAsString(FormDrawing.read(page,
                        form.fields().stream().map(io.mateu.workflow.domain.Field::id).toList()));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("its drawing " + name + " cannot be used: " + e.getMessage(), e);
            }
        }
        return null;
    }

    /**
     * Deletes forms previously imported from this source that are no longer present. Scoped by the
     * registry to imported forms, so hand-authored forms are never touched. Forms have no lifecycle status, so pruning removes them (unlike workflow
     * definitions, which are archived); a form carries no running state, so this is safe.
     */
    public void pruneRemovedForms(String repositoryUrl, Set<String> importedIds, List<String> pruned) {
        var previous = importedDefinitionsRegistry.idsFor(NAMESPACE, repositoryUrl);
        for (var id : previous) {
            if (importedIds.contains(id)) {
                continue;
            }
            formRepository.findById(id).ifPresent(form -> {
                formRepository.deleteAllById(List.of(id));
                log.info("Pruned (deleted) form '{}' (id={}) — no longer in {}", form.name(), id, repositoryUrl);
                pruned.add(form.name() + " [" + id + "]");
            });
        }
        importedDefinitionsRegistry.replace(NAMESPACE, repositoryUrl, importedIds);
    }

    public record ImportFormsResult(List<String> imported, List<String> errors, List<String> pruned) {}
}
