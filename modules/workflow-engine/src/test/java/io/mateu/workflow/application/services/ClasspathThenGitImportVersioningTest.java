package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.infra.config.DirectoryImportProperties;
import io.mateu.workflow.infra.out.classpath.ClasspathTaskContractRepository;
import io.mateu.workflow.infra.out.classpath.ClasspathWorkflowDefinitionImporter;
import io.mateu.workflow.infra.out.persistence.WorkflowDefinitionVersionEntity;
import io.mateu.workflow.infra.out.persistence.WorkflowDefinitionVersionEntityRepository;
import io.mateu.workflow.webhook.InMemoryImportedDefinitionsRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The same file imported from the classpath at boot and then from a Git clone (or a directory)
 * records one version, not two: the two import paths build the definition slightly differently
 * (the classpath import stamps each step with the definition's id), and that must not read as a
 * content change.
 */
class ClasspathThenGitImportVersioningTest {

    private static final String DEFINITION = """
            id: booking
            name: Booking
            steps:
              - id: start
                type: START
                name: Start
              - id: reserve
                type: ACTION
                name: Reserve
                preconditionStepId: start
              - id: end
                type: END
                name: End
                preconditionStepId: reserve
            """;

    /** The versioning service over an in-memory version history. */
    private final List<WorkflowDefinitionVersionEntity> history = new ArrayList<>();
    private final WorkflowDefinitionVersioningService versioning = versioningOverHistory();

    /** A repository that does what the JPA one does on save: reconcile the version. */
    private final Map<String, WorkflowDefinition> rows = new HashMap<>();
    private final WorkflowDefinitionRepository repository = new WorkflowDefinitionRepository() {
        @Override public Optional<WorkflowDefinition> findById(String id) { return Optional.ofNullable(rows.get(id)); }
        @Override public String save(WorkflowDefinition d) {
            rows.put(d.id(), d.withVersion(versioning.reconcile(d)));
            return d.id();
        }
        @Override public List<WorkflowDefinition> findAll() { return List.copyOf(rows.values()); }
        @Override public void deleteAllById(List<String> ids) { ids.forEach(rows::remove); }
    };

    private final TaskReferenceResolver tasks = new TaskReferenceResolver(new ClasspathTaskContractRepository());

    private WorkflowDefinitionVersioningService versioningOverHistory() {
        var versions = mock(WorkflowDefinitionVersionEntityRepository.class);
        when(versions.findTopByDefinitionIdOrderByVersionDesc(anyString())).thenAnswer(call -> history.stream()
                .filter(v -> v.getDefinitionId().equals(call.getArgument(0)))
                .reduce((a, b) -> b));
        when(versions.save(any())).thenAnswer(call -> {
            history.add(call.getArgument(0));
            return call.getArgument(0);
        });
        return new WorkflowDefinitionVersioningService(versions);
    }

    @Test
    void anIdenticalGitImportAfterTheClasspathImportRecordsNoNewVersion(
            @TempDir Path classpathRoot, @TempDir Path clone) throws Exception {
        Files.writeString(Files.createDirectories(classpathRoot.resolve("workflows")).resolve("booking.yaml"), DEFINITION);
        Files.writeString(clone.resolve("booking.yaml"), DEFINITION);

        // Boot: the classpath import.
        var importer = new ClasspathWorkflowDefinitionImporter(repository, new WorkflowDefinitionValidator(), tasks);
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[]{classpathRoot.toUri().toURL()}, previous)) {
            thread.setContextClassLoader(loader);
            importer.importDefinitions();
        } finally {
            thread.setContextClassLoader(previous);
        }
        assertThat(history).extracting(WorkflowDefinitionVersionEntity::getVersion).containsExactly(1);

        // Then the Git import of the same content (a clone is imported as a directory).
        var directoryImport = new ImportWorkflowDefinitionsFromDirectoryUseCase(
                mock(DirectoryImportProperties.class), repository, new InMemoryImportedDefinitionsRegistry(),
                new WorkflowDefinitionValidator(), tasks);
        var errors = new ArrayList<String>();
        directoryImport.scanAndImport(clone, new ArrayList<>(), errors, new LinkedHashSet<>());

        assertThat(errors).isEmpty();
        assertThat(history).extracting(WorkflowDefinitionVersionEntity::getVersion).containsExactly(1);
        assertThat(rows.get("booking").version()).isEqualTo(1);

        // A real change still records v2.
        Files.writeString(clone.resolve("booking.yaml"), DEFINITION.replace("name: Reserve", "name: Reserve the room"));
        directoryImport.scanAndImport(clone, new ArrayList<>(), errors, new LinkedHashSet<>());
        assertThat(errors).isEmpty();
        assertThat(history).extracting(WorkflowDefinitionVersionEntity::getVersion).containsExactly(1, 2);
    }

    /**
     * Two files declaring one id are refused, so re-importing an unchanged source records nothing — they used
     * to be saved one over the other and each import recorded two more versions.
     */
    @Test
    void twoFilesDeclaringOneIdRecordNoVersionHoweverOftenTheyAreImported(@TempDir Path clone) throws Exception {
        Files.writeString(clone.resolve("booking.yaml"), DEFINITION);
        var directoryImport = new ImportWorkflowDefinitionsFromDirectoryUseCase(
                mock(DirectoryImportProperties.class), repository, new InMemoryImportedDefinitionsRegistry(),
                new WorkflowDefinitionValidator(), tasks);
        directoryImport.handle(List.of(clone.toString()));
        assertThat(history).extracting(WorkflowDefinitionVersionEntity::getVersion).containsExactly(1);

        Files.writeString(Files.createDirectories(clone.resolve("old")).resolve("booking-copy.yaml"),
                DEFINITION.replace("name: Reserve", "name: Reserve the room"));
        for (int boot = 0; boot < 3; boot++) {
            var result = directoryImport.handle(List.of(clone.toString()));
            assertThat(result.errors()).anySatisfy(e -> assertThat(e).contains("the id 'booking'"));
        }

        assertThat(history).extracting(WorkflowDefinitionVersionEntity::getVersion).containsExactly(1);
        assertThat(rows.get("booking").steps()).extracting(s -> s.name()).contains("Reserve");
        assertThat(rows.get("booking").archived()).isFalse();
    }

    private static final String WITH_A_CARD = DEFINITION.replace("name: Booking", "name: Booking\nsensitiveVariables: [cardNumber]");

    private void boots(Path root, String content, InMemoryImportedDefinitionsRegistry registry) throws Exception {
        Files.writeString(Files.createDirectories(root.resolve("workflows")).resolve("booking.yaml"), content);
        var importer = new ClasspathWorkflowDefinitionImporter(repository, new WorkflowDefinitionValidator(), tasks);
        if (registry != null) {
            org.springframework.test.util.ReflectionTestUtils.setField(importer, "registry", registry);
        }
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        try (var loader = new URLClassLoader(new URL[]{root.toUri().toURL()}, previous)) {
            thread.setContextClassLoader(loader);
            importer.importDefinitions();
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private List<Integer> versions() {
        return history.stream().map(WorkflowDefinitionVersionEntity::getVersion).toList();
    }

    @Test
    void theVariablesOnlyTheFileProtectsAreAddedToTheStoredOneAndNothingElse(@TempDir Path root) throws Exception {
        boots(root, DEFINITION, null);
        rows.computeIfPresent("booking", (id, was) -> was.withRuntimeStatus(io.mateu.workflow.domain.aggregates.WorkflowStatus.DISABLED));
        var before = rows.get("booking");
        boots(root, WITH_A_CARD.replace("name: Reserve", "name: Reserve now"), null);
        assertThat(versions()).containsExactly(1, 2);
        assertThat(rows.get("booking")).isEqualTo(before.withSensitiveVariables(List.of("cardNumber")).withVersion(2));

        // The same file again, and any other change of it, are skipped as ever.
        boots(root, WITH_A_CARD.replace("name: Reserve", "name: Reserve now"), null);
        boots(root, WITH_A_CARD.replace("name: Reserve", "name: Reserve later"), null);
        assertThat(versions()).containsExactly(1, 2);
    }

    /** The stored step may be another by now, so what the file's step says of its outputs is added by name. */
    @Test
    void theSensitiveOutputsOfAStepOfTheFileAreAddedByTheirNames(@TempDir Path root) throws Exception {
        boots(root, DEFINITION, null);
        var steps = rows.get("booking").steps();
        boots(root, DEFINITION.replace("name: Reserve", "name: Reserve now\n    outputVariables: [token]\n    sensitiveOutputs: true"), null);
        assertThat(versions()).containsExactly(1, 2);
        assertThat(rows.get("booking").sensitiveVariablePatterns()).containsExactly("token");
        assertThat(rows.get("booking").steps()).isEqualTo(steps);
    }

    /** The stored one indexes the variable in clear: it cannot also declare it sensitive. */
    @Test
    void aStoredOneThatCannotTakeTheVariableIsLeftAsItIs(@TempDir Path root) throws Exception {
        boots(root, DEFINITION.replace("name: Booking", "name: Booking\nsearchAttributes: {card: \"${cardNumber}\"}"), null);
        var before = rows.get("booking");
        boots(root, WITH_A_CARD, null);
        assertThat(versions()).containsExactly(1);
        assertThat(rows.get("booking")).isEqualTo(before);
    }

    /** A rolling deployment: nodes with the old file and the new one start in any order. */
    @Test
    void nodesWithDifferentFilesDoNotTakeTheDefinitionBackAndForth(@TempDir Path root) throws Exception {
        var withThePhone = WITH_A_CARD.replace("[cardNumber]", "[phone]");
        for (int round = 0; round < 3; round++) {
            boots(root, DEFINITION, null);
            boots(root, WITH_A_CARD, null);
            boots(root, withThePhone, null);
        }
        assertThat(versions()).containsExactly(1, 2, 3);
        assertThat(rows.get("booking").sensitiveVariables()).containsExactlyInAnyOrder("cardNumber", "phone");
    }

    @Test
    void aDefinitionAnotherSourceManagesIsLeftToIt(@TempDir Path root) throws Exception {
        boots(root, DEFINITION, null);
        var registry = new InMemoryImportedDefinitionsRegistry();
        registry.replace("workflow", "https://git.example/flows", java.util.Set.of("booking"));
        boots(root, WITH_A_CARD, registry);
        assertThat(versions()).containsExactly(1);
    }
}
