package io.mateu.workflow.application.usecases.directoryimport;

import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.NodePosition;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.infra.config.DirectoryImportProperties;
import io.mateu.workflow.webhook.InMemoryImportedDefinitionsRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Importing definitions from a directory on disk — the thing a mounted volume, a checkout beside
 * the app, or anything that writes definitions needs, and which until now could only be had by
 * committing them and letting the engine clone.
 */
class ImportWorkflowDefinitionsFromDirectoryTest {

    private final WorkflowDefinitionRepository repository = mock(WorkflowDefinitionRepository.class);
    private final InMemoryImportedDefinitionsRegistry registry = new InMemoryImportedDefinitionsRegistry();
    private final ImportWorkflowDefinitionsFromDirectoryUseCase useCase =
            new ImportWorkflowDefinitionsFromDirectoryUseCase(
                    mock(DirectoryImportProperties.class), repository, registry,
                    new WorkflowDefinitionValidator(),
                    new io.mateu.workflow.application.services.TaskReferenceResolver(
                            new io.mateu.workflow.infra.out.classpath.ClasspathTaskContractRepository()));

    private void write(Path dir, String name, String id) throws IOException {
        Files.writeString(dir.resolve(name), """
                id: %s
                name: %s
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: end
                    type: END
                    name: End
                    preconditionStepId: start
                """.formatted(id, id));
    }

    private List<WorkflowDefinition> saved() {
        var captor = ArgumentCaptor.forClass(WorkflowDefinition.class);
        verify(repository, atLeast(0)).save(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void retentionIsImportedAndABadOneRefusesTheFile(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("kept.yaml"), """
                id: kept
                name: Kept
                version: 1
                retention: {completed: P30D, error: P180D}
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        Files.writeString(dir.resolve("zero.yaml"), """
                id: zero
                name: Zero
                version: 1
                retention: P0D
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        Files.writeString(dir.resolve("month.yaml"), """
                id: month
                name: Month
                version: 1
                retention: P1M
                steps:
                  - id: start
                    type: START
                    name: Start
                """);

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(saved()).extracting(WorkflowDefinition::id).contains("kept").doesNotContain("month");
        var kept = saved().stream().filter(d -> d.id().equals("kept")).findFirst().orElseThrow();
        assertThat(kept.retention()).isEqualTo(io.mateu.workflow.domain.aggregates.ProcessRetention.perStatus(
                java.util.Map.of("completed", "P30D", "error", "P180D")));
        // P1M is refused by the file's schema before anything is bound; P0D passes the pattern and is
        // refused by the shared rules when the repository validates the definition it saves.
        assertThat(result.errors()).anySatisfy(e -> assertThat(e).contains("month.yaml").contains("/retention"));
        new WorkflowDefinitionValidator().validate(kept);
        var zero = saved().stream().filter(d -> d.id().equals("zero")).findFirst().orElseThrow();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new WorkflowDefinitionValidator().validate(zero))
                .hasMessageContaining("longer than zero");
    }

    @Test
    void tagsAreImportedAndABadTagRefusesTheFile(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("tagged.yaml"), """
                id: tagged
                name: Tagged
                version: 1
                tags: [billing, team:payments]
                steps:
                  - id: start
                    type: START
                    name: Start
                """);
        Files.writeString(dir.resolve("bad.yaml"), """
                id: bad
                name: Bad
                version: 1
                tags: ["bad tag"]
                steps:
                  - id: start
                    type: START
                    name: Start
                """);

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(saved()).extracting(WorkflowDefinition::id).containsExactly("tagged");
        assertThat(saved().get(0).tags()).containsExactly("billing", "team:payments");
        assertThat(saved().get(0).hasTag("TEAM:PAYMENTS")).isTrue();
        assertThat(saved().get(0).searchableText()).contains("billing");
        // Refused by the schema before the record's own rules run: the message names the offending entry.
        assertThat(result.errors()).singleElement().asString().contains("bad.yaml").contains("/tags/0");
    }

    @Test
    void importsEveryDefinitionUnderTheDirectory(@TempDir Path dir) throws Exception {
        write(dir, "one.yml.ec", "one");
        Files.createDirectories(dir.resolve("nested"));
        write(dir.resolve("nested"), "two.yml.ec", "two");
        Files.writeString(dir.resolve("README.md"), "not a definition");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).isEmpty();
        assertThat(saved()).extracting(WorkflowDefinition::id).containsExactlyInAnyOrder("one", "two");
        assertThat(result.imported()).hasSize(2);
    }

    private void writeArranged(Path dir, String name, String body) throws IOException {
        Files.writeString(dir.resolve(name), """
                name: Arranged
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: end
                    type: END
                    name: End
                    preconditionStepId: start
                %s
                """.formatted(body));
    }

    /**
     * The arrangement has to survive the rebuild that assigns a derived id — a file with no id of
     * its own goes through a narrower constructor, which is where a field that is not threaded
     * through is silently lost. It is also the commonest kind of file: most authors never write one.
     */
    @Test
    void aFileWithNoIdKeepsItsArrangement(@TempDir Path dir) throws Exception {
        writeArranged(dir, "arranged.ec", """
                layout:
                  start: {x: 60, y: 160}
                  end: {x: 420, y: 160}""");

        useCase.handle(List.of(dir.toString()));

        assertThat(saved()).singleElement().satisfies(def -> {
            assertThat(def.id()).isEqualTo("arranged");
            assertThat(def.layout()).containsOnlyKeys("start", "end");
            assertThat(def.layout().get("end")).isEqualTo(new NodePosition(420, 160));
        });
    }

    /** A workflow nobody arranged imports with no arrangement at all, not with an empty one. */
    @Test
    void aFileWithNoLayoutImportsWithoutOne(@TempDir Path dir) throws Exception {
        write(dir, "plain.ec", "plain");

        useCase.handle(List.of(dir.toString()));

        assertThat(saved()).singleElement()
                .satisfies(def -> assertThat(def.layout()).isNull());
    }

    /**
     * A coordinate for a step that has since been deleted is a stale coordinate, not a broken
     * workflow. It imports, and the graph simply has nothing to draw at it — refusing the file
     * would make deleting a step from a YAML by hand a way to break the import.
     */
    @Test
    void aLayoutEntryForAStepThatIsGoneDoesNotRefuseTheFile(@TempDir Path dir) throws Exception {
        writeArranged(dir, "stale.ec", """
                layout:
                  start: {x: 60, y: 160}
                  removed-long-ago: {x: 999, y: 999}""");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).isEmpty();
        assertThat(saved()).singleElement().satisfies(def ->
                assertThat(def.layout()).containsKey("removed-long-ago"));
    }

    @Test
    void aDirectoryThatIsNotThereIsAnErrorRatherThanASilence(@TempDir Path dir) {
        // The failure mode this exists to avoid: a typo in the mount path, an engine that starts
        // clean and a definition list that is empty for no stated reason.
        var result = useCase.handle(List.of(dir.resolve("nope").toString()));

        assertThat(result.imported()).isEmpty();
        assertThat(result.errors()).singleElement().satisfies(error -> {
            assertThat(error).startsWith("Directory ");
            assertThat(error).contains("not a directory");
        });
    }

    @Test
    void aDefinitionThatLeavesTheDirectoryIsPrunedOnTheNextImport(@TempDir Path dir) throws Exception {
        write(dir, "one.yml.ec", "one");
        write(dir, "two.yml.ec", "two");
        useCase.handle(List.of(dir.toString()));
        assertThat(registry.idsFor("workflow", dir.toAbsolutePath().normalize().toString())).containsExactlyInAnyOrder("one", "two");

        Files.delete(dir.resolve("two.yml.ec"));
        var gone = new WorkflowDefinition("two", "two", 1, null, false, 0, false, null, 0, List.of());
        when(repository.findById("two")).thenReturn(Optional.of(gone));

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.pruned()).singleElement().satisfies(p -> assertThat(p).contains("two"));
        verify(repository).save(argThat(d -> "two".equals(d.id()) && d.archived()));
    }

    @Test
    void aDefinitionWhoseFileComesBackIsReactivated(@TempDir Path dir) throws Exception {
        write(dir, "foo.ec.yaml", "foo");
        useCase.handle(List.of(dir.toString()));

        // The file goes: pruning archives the definition.
        Files.delete(dir.resolve("foo.ec.yaml"));
        var active = new WorkflowDefinition("foo", "foo", 1, null, false, 0, false, null, 0, List.of());
        when(repository.findById("foo")).thenReturn(Optional.of(active));
        assertThat(useCase.handle(List.of(dir.toString())).pruned()).singleElement()
                .satisfies(p -> assertThat(p).contains("foo"));

        // The same file comes back: the definition is put back into service.
        write(dir, "foo.ec.yaml", "foo");
        when(repository.findById("foo")).thenReturn(Optional.of(active.withArchived(true)));
        var back = useCase.handle(List.of(dir.toString()));

        assertThat(back.pruned()).isEmpty();
        assertThat(saved()).last().satisfies(d -> {
            assertThat(d.id()).isEqualTo("foo");
            assertThat(d.archived()).isFalse();
        });
        assertThat(registry.idsFor("workflow", dir.toAbsolutePath().normalize().toString())).containsExactly("foo");
    }

    @Test
    void anOperatorsArchiveSurvivesTheImportWhileTheFileStays(@TempDir Path dir) throws Exception {
        write(dir, "foo.ec.yaml", "foo");
        useCase.handle(List.of(dir.toString()));

        // Archived by an operator; the file never left.
        var archived = new WorkflowDefinition("foo", "foo", 1, null, false, 0, false, null, 0, List.of())
                .withArchived(true);
        when(repository.findById("foo")).thenReturn(Optional.of(archived));
        useCase.handle(List.of(dir.toString()));

        // The first import's save, then the re-import's — which keeps the archive, and nothing after it.
        assertThat(saved()).hasSize(2).last().satisfies(d -> assertThat(d.archived()).isTrue());
    }

    @Test
    void oneBadFileCostsThatFileAndNothingElse(@TempDir Path dir) throws Exception {
        write(dir, "good.yml.ec", "good");
        Files.writeString(dir.resolve("broken.ec"), "{ this is not json");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).singleElement().satisfies(e -> assertThat(e).contains("broken.ec"));
        assertThat(saved()).extracting(WorkflowDefinition::id).containsExactly("good");
    }

    @Test
    void aFileThatBreaksDoesNotArchiveItsDefinitionAndTheNextCleanImportPrunesAsUsual(@TempDir Path dir) throws Exception {
        write(dir, "order.yml.ec", "order");
        write(dir, "invoice.yml.ec", "invoice");
        useCase.handle(List.of(dir.toString()));
        var order = new WorkflowDefinition("order", "order", 1, null, false, 0, false, null, 0, List.of());
        var invoice = new WorkflowDefinition("invoice", "invoice", 1, null, false, 0, false, null, 0, List.of());
        when(repository.findById("order")).thenReturn(Optional.of(order));
        when(repository.findById("invoice")).thenReturn(Optional.of(invoice));

        // A typo pushed to the source: order.yml.ec no longer parses.
        Files.writeString(dir.resolve("order.yml.ec"), "{ this is not json");
        var broken = useCase.handle(List.of(dir.toString()));

        assertThat(broken.pruned()).isEmpty();
        verify(repository, never()).save(argThat(WorkflowDefinition::archived));
        assertThat(broken.errors()).anySatisfy(e -> assertThat(e).contains("order.yml.ec"))
                .anySatisfy(e -> assertThat(e).contains("Pruning skipped").contains("no definition was archived"));
        assertThat(registry.idsFor("workflow", dir.toAbsolutePath().normalize().toString()))
                .containsExactlyInAnyOrder("order", "invoice");

        // Fixed, and invoice removed: a clean import prunes invoice and only invoice.
        write(dir, "order.yml.ec", "order");
        Files.delete(dir.resolve("invoice.yml.ec"));
        var clean = useCase.handle(List.of(dir.toString()));

        assertThat(clean.pruned()).singleElement().satisfies(pr -> assertThat(pr).contains("invoice"));
        verify(repository).save(argThat(d -> "invoice".equals(d.id()) && d.archived()));
        verify(repository, never()).save(argThat(d -> "order".equals(d.id()) && d.archived()));
    }

    private void writeWithoutId(Path dir, String name, String workflowName) throws IOException {
        Files.writeString(dir.resolve(name), """
                name: %s
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: end
                    type: END
                    name: End
                    preconditionStepId: start
                """.formatted(workflowName));
    }

    @Test
    void aFileWithNoIdKeepsTheSameIdOnEveryImport(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("sagas"));
        writeWithoutId(dir.resolve("sagas"), "onboarding.yml.ec", "Onboarding");

        useCase.handle(List.of(dir.toString()));
        useCase.handle(List.of(dir.toString()));

        // It used to be a fresh UUID per import, so the second import could not find what the first
        // one had created from this very file and inserted another copy. With a git webhook wired
        // up, every push added one.
        assertThat(saved()).extracting(WorkflowDefinition::id)
                .containsExactly("sagas.onboarding", "sagas.onboarding");
    }

    @Test
    void theCompoundWorkflowSuffixesAreImportedAndStrippedFromTheDerivedId(@TempDir Path dir) throws Exception {
        writeWithoutId(dir, "order.workflow.yaml", "Order");
        writeWithoutId(dir, "invoice.workflow.yml", "Invoice");
        writeWithoutId(dir, "refund.ec.yaml", "Refund");
        writeWithoutId(dir, "payment.ec.yml", "Payment");
        Files.createDirectories(dir.resolve("sagas"));
        writeWithoutId(dir.resolve("sagas"), "onboarding.workflow.yaml", "Onboarding");

        var result = useCase.handle(List.of(dir.toString()));

        // order.workflow.yaml is the workflow "order", not "order.workflow"; each file once.
        assertThat(result.errors()).isEmpty();
        assertThat(saved()).extracting(WorkflowDefinition::id)
                .containsExactlyInAnyOrder("order", "invoice", "refund", "payment", "sagas.onboarding");
    }

    @Test
    void aCompoundSuffixFileWithAnExplicitIdKeepsIt(@TempDir Path dir) throws Exception {
        write(dir, "order.workflow.yaml", "order-v2");

        useCase.handle(List.of(dir.toString()));

        assertThat(saved()).extracting(WorkflowDefinition::id).containsExactly("order-v2");
    }

    @Test
    void aFileWithNoIdIsPrunedWhenItGoesAway(@TempDir Path dir) throws Exception {
        writeWithoutId(dir, "nameless.ec", "Nameless");
        useCase.handle(List.of(dir.toString()));

        // Pruning is what an unreconcilable id cost: the import used to track explicit ids only,
        // so a file with none could never be recognised as gone.
        assertThat(registry.idsFor("workflow", dir.toAbsolutePath().normalize().toString())).containsExactly("nameless");

        Files.delete(dir.resolve("nameless.ec"));
        when(repository.findById("nameless")).thenReturn(Optional.of(
                new WorkflowDefinition("nameless", "Nameless", 1, null, false, 0, false, null, 0, List.of())));

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.pruned()).hasSize(1);
    }

    @Test
    void aPathDerivedIdNeverTakesOneAnotherFileDeclares(@TempDir Path dir) throws Exception {
        // Declared in a file the walk may well reach second, which is why the ids are collected
        // before anything is imported: by then the derived one would already have been saved over.
        write(dir, "elsewhere.ec", "sagas.onboarding");
        Files.createDirectories(dir.resolve("sagas"));
        writeWithoutId(dir.resolve("sagas"), "onboarding.ec", "Onboarding");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).hasSize(1);
        assertThat(result.errors().getFirst()).contains("sagas/onboarding.ec", "sagas.onboarding");
        // The declared one is untouched: an explicit id is a promise its author made, a derived one
        // is a default, and silently overwriting the first with the second is worse than the
        // duplication this whole change is about.
        assertThat(saved()).extracting(WorkflowDefinition::id).containsExactly("sagas.onboarding");
    }

    /**
     * Flow authorization survives the import, with and without an {@code id} in the file. Every imported file is
     * rebuilt (as a declaration, and with a path-derived id when it has none), and both rebuilds used to drop
     * {@code requiredScopes}/{@code requiredRoles}: a restricted definition was imported open.
     */
    @Test
    void requiredScopesAndRolesAreImportedWithAndWithoutAnId(@TempDir Path dir) throws Exception {
        var body = """
                name: Payroll
                version: 1
                requiredScopes: [payroll:start]
                requiredRoles: [payroll-admins]
                steps:
                  - id: start
                    type: START
                    name: Start
                """;
        Files.writeString(dir.resolve("with-id.yaml"), "id: payroll\n" + body);
        Files.writeString(dir.resolve("no-id.yaml"), body);

        useCase.handle(List.of(dir.toString()));

        assertThat(saved()).hasSize(2).allSatisfy(definition -> {
            assertThat(definition.requiredScopes()).containsExactly("payroll:start");
            assertThat(definition.requiredRoles()).containsExactly("payroll-admins");
        });
    }

    /**
     * An id belongs to one file. Two files declaring it used to import one after the other, in whatever order
     * the file system listed them: the survivor was arbitrary and, on JPA, each import recorded two versions.
     */
    @Test
    void twoFilesDeclaringOneIdAreAnErrorNamingBothAndNeitherIsImported(@TempDir Path dir) throws Exception {
        write(dir, "order.ec.yaml", "order");
        Files.createDirectories(dir.resolve("old"));
        write(dir.resolve("old"), "order-copy.ec.yaml", "order");
        write(dir, "invoice.ec.yaml", "invoice");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).hasSize(2)
                .anySatisfy(e -> assertThat(e).startsWith("File order.ec.yaml:").contains("the id 'order'")
                        .contains(Path.of("old", "order-copy.ec.yaml").toString()))
                .anySatisfy(e -> assertThat(e).startsWith("File " + Path.of("old", "order-copy.ec.yaml") + ":")
                        .contains("the id 'order'").contains("order.ec.yaml"));
        assertThat(saved()).extracting(WorkflowDefinition::id).containsExactly("invoice");
    }

    @Test
    void aDefinitionDeclaredTwiceIsNotArchivedWhileTheSourceSaysSo(@TempDir Path dir) throws Exception {
        write(dir, "order.ec.yaml", "order");
        useCase.handle(List.of(dir.toString()));
        when(repository.findById("order")).thenReturn(Optional.of(
                new WorkflowDefinition("order", "order", 1, null, false, 0, false, null, 0, List.of())));

        write(dir, "order-copy.ec.yaml", "order");
        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.pruned()).isEmpty();
        verify(repository, never()).save(argThat(WorkflowDefinition::archived));
        assertThat(result.errors()).anySatisfy(e -> assertThat(e).contains("Pruning skipped"));
    }

    @Test
    void filesAreImportedInPathOrder(@TempDir Path dir) throws Exception {
        for (var name : List.of("m", "z", "a", "k", "b")) {
            write(dir, name + ".ec.yaml", name);
        }

        useCase.handle(List.of(dir.toString()));

        assertThat(saved()).extracting(WorkflowDefinition::id).containsExactly("a", "b", "k", "m", "z");
    }

    /**
     * A workflow file whose {@code name} key is misspelled (or that is empty) used to be skipped without a word
     * — and, no longer imported, its definition was archived by the prune as if the file had been removed.
     */
    @Test
    void aWorkflowFileWithAMisspelledNameIsAnErrorAndItsDefinitionIsNotArchived(@TempDir Path dir) throws Exception {
        write(dir, "order.ec", "order");
        useCase.handle(List.of(dir.toString()));
        when(repository.findById("order")).thenReturn(Optional.of(
                new WorkflowDefinition("order", "order", 1, null, false, 0, false, null, 0, List.of())));

        Files.writeString(dir.resolve("order.ec"), """
                id: order
                nmae: Order
                steps:
                  - { id: start, type: START, name: Start }
                """);
        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).anySatisfy(e -> assertThat(e).startsWith("File order.ec:")
                        .contains("not a workflow definition").contains("'name'"))
                .anySatisfy(e -> assertThat(e).contains("Pruning skipped"));
        assertThat(result.pruned()).isEmpty();
        verify(repository, never()).save(argThat(WorkflowDefinition::archived));
    }

    @Test
    void anEmptyWorkflowFileAndOneWithoutStepsAreErrors(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("empty.ec.yaml"), "");
        Files.writeString(dir.resolve("no-steps.workflow.yaml"), "id: no-steps\nname: No steps\n");
        // No suffix says it is a workflow, but its steps do.
        Files.writeString(dir.resolve("plain.yaml"), """
                id: plain
                steps:
                  - { id: start, type: START, name: Start }
                """);

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).hasSize(3)
                .anySatisfy(e -> assertThat(e).startsWith("File empty.ec.yaml:").contains("'name'"))
                .anySatisfy(e -> assertThat(e).startsWith("File no-steps.workflow.yaml:").contains("'steps'"))
                .anySatisfy(e -> assertThat(e).startsWith("File plain.yaml:").contains("'name'"));
        assertThat(saved()).isEmpty();
    }

    /** The scan reads every .json and .yaml under the root; what is no workflow is still none of its business. */
    @Test
    void aFileThatIsNoWorkflowIsSkippedWithoutAnError(@TempDir Path dir) throws Exception {
        write(dir, "order.ec.yaml", "order");
        Files.writeString(dir.resolve("package.json"), "{\"name\": \"docs\", \"version\": \"1.0.0\"}");
        Files.writeString(dir.resolve("signup.yaml"), "id: signup\nname: Sign up\nfields:\n  - { id: email, type: text }\n");
        Files.writeString(dir.resolve("pipeline.yml"), "steps:\n  - { label: build, command: make }\n");
        Files.writeString(dir.resolve("blank.yaml"), "");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).isEmpty();
        assertThat(saved()).extracting(WorkflowDefinition::id).containsExactly("order");
    }
}
