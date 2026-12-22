package io.mateu.workflow.application.usecases.directoryimport;

import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.out.FormsMetrics;
import io.mateu.workflow.domain.Form;
import io.mateu.workflow.infra.config.FormsDirectoryImportProperties;
import io.mateu.workflow.webhook.InMemoryImportedDefinitionsRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** Importing forms from a directory on disk, without a commit standing between the two. */
class ImportFormsFromDirectoryTest {

    private final FormRepository repository = mock(FormRepository.class);
    private final InMemoryImportedDefinitionsRegistry registry = new InMemoryImportedDefinitionsRegistry();
    private final ImportFormsFromDirectoryUseCase useCase = new ImportFormsFromDirectoryUseCase(
            mock(FormsDirectoryImportProperties.class), repository, mock(FormsMetrics.class), registry);

    private void write(Path dir, String name, String id) throws IOException {
        Files.writeString(dir.resolve(name), """
                id: %s
                name: %s
                fields:
                  - id: comment
                    label: Comment
                    dataType: string
                """.formatted(id, id));
    }

    private List<Form> saved() {
        var captor = ArgumentCaptor.forClass(Form.class);
        verify(repository, atLeast(0)).save(captor.capture());
        return captor.getAllValues();
    }

    @Test
    void importsEveryFormUnderTheDirectory(@TempDir Path dir) throws Exception {
        write(dir, "one.yml", "one");
        write(dir, "two.ecform", "two");
        Files.writeString(dir.resolve("README.md"), "not a form");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).isEmpty();
        assertThat(saved()).extracting(Form::id).containsExactlyInAnyOrder("one", "two");
    }

    @Test
    void aDirectoryThatIsNotThereIsAnErrorRatherThanASilence(@TempDir Path dir) {
        var result = useCase.handle(List.of(dir.resolve("nope").toString()));

        assertThat(result.imported()).isEmpty();
        assertThat(result.errors()).singleElement().satisfies(error ->
                assertThat(error).startsWith("Directory ").contains("not a directory"));
    }

    @Test
    void aFormThatLeavesTheDirectoryIsPrunedOnTheNextImport(@TempDir Path dir) throws Exception {
        write(dir, "one.yml", "one");
        write(dir, "two.yml", "two");
        useCase.handle(List.of(dir.toString()));

        Files.delete(dir.resolve("two.yml"));
        when(repository.findById("two")).thenReturn(Optional.of(new Form("two", "two", null, List.of())));

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.pruned()).singleElement().satisfies(p -> assertThat(p).contains("two"));
        verify(repository).deleteAllById(List.of("two"));
    }

    @Test
    void aFormWhoseFileFailsIsNotDeletedAndIsPrunedOnceTheSourceImportsCleanly(@TempDir Path dir) throws Exception {
        write(dir, "one.yml", "one");
        write(dir, "two.yml", "two");
        useCase.handle(List.of(dir.toString()));

        // A typo pushed to the source: the file is still there, it just cannot be read.
        Files.writeString(dir.resolve("two.yml"), "id: two\nname: [unclosed\n");
        when(repository.findById("two")).thenReturn(Optional.of(new Form("two", "two", null, List.of())));

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.pruned()).isEmpty();
        verify(repository, never()).deleteAllById(any());
        assertThat(result.errors()).anySatisfy(e -> assertThat(e).startsWith("Pruning skipped for "));

        // Once the source is clean and the file is really gone, it is pruned as usual.
        Files.delete(dir.resolve("two.yml"));
        var clean = useCase.handle(List.of(dir.toString()));
        assertThat(clean.pruned()).singleElement().satisfies(p -> assertThat(p).contains("two"));
    }

    private void writeWithoutId(Path dir, String name, String formName) throws IOException {
        Files.writeString(dir.resolve(name), """
                name: %s
                fields:
                  - id: comment
                    label: Comment
                    dataType: string
                """.formatted(formName));
    }

    @Test
    void aFormWithNoIdKeepsTheSameIdOnEveryImport(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("checkin"));
        writeWithoutId(dir.resolve("checkin"), "walk.ecform", "Walk");

        useCase.handle(List.of(dir.toString()));
        useCase.handle(List.of(dir.toString()));

        // A fresh UUID per import made the file unreconcilable with the form it had produced, so
        // every import added another copy of it.
        assertThat(saved()).extracting(Form::id).containsExactly("checkin.walk", "checkin.walk");
        // And it can be pruned now, which is the other half of what an unstable id cost.
        assertThat(registry.idsFor("form", dir.toAbsolutePath().normalize().toString())).containsExactly("checkin.walk");
    }

    @Test
    void aPathDerivedIdNeverTakesOneAnotherFormDeclares(@TempDir Path dir) throws Exception {
        write(dir, "elsewhere.ecform", "checkin.walk");
        Files.createDirectories(dir.resolve("checkin"));
        writeWithoutId(dir.resolve("checkin"), "walk.ecform", "Walk");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).hasSize(1);
        assertThat(saved()).extracting(Form::id).containsExactly("checkin.walk");
    }

    /**
     * An invalid form is reported by the import and not kept, on the default (memory) store as on a
     * database: the check is the store's, whichever it is.
     */
    @Test
    void anInvalidFormIsRefusedByTheImportOnTheMemoryStoreToo(@TempDir Path dir) throws Exception {
        write(dir, "good.ecform", "good");
        Files.writeString(dir.resolve("dup.ecform"), """
                id: dup
                name: Two fields, one id
                fields:
                  - { id: decision, label: Decision, dataType: string, required: true }
                  - { id: decision, label: Other decision, dataType: string }
                """);
        Files.writeString(dir.resolve("script.ecform"), """
                id: script
                name: A script for an image
                fields:
                  - { id: logo, element: image, src: "javascript:alert(1)" }
                """);
        var memory = new io.mateu.workflow.infra.out.memory.InMemoryFormRepository();

        var result = new ImportFormsFromDirectoryUseCase(mock(FormsDirectoryImportProperties.class), memory,
                mock(FormsMetrics.class), new InMemoryImportedDefinitionsRegistry()).handle(List.of(dir.toString()));

        assertThat(memory.findAll()).extracting(Form::id).containsExactly("good");
        assertThat(result.errors()).hasSize(2);
    }

    /** An id belongs to one file: two declaring it used to be saved one over the other, in no fixed order. */
    @Test
    void twoFilesDeclaringOneIdAreAnErrorNamingBothAndNeitherIsImported(@TempDir Path dir) throws Exception {
        write(dir, "approval.yml", "approval");
        write(dir, "approval-copy.ecform", "approval");
        write(dir, "survey.yml", "survey");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).hasSize(2)
                .anySatisfy(e -> assertThat(e).startsWith("File approval.yml:").contains("the id 'approval'")
                        .contains("approval-copy.ecform"))
                .anySatisfy(e -> assertThat(e).startsWith("File approval-copy.ecform:").contains("approval.yml"));
        assertThat(saved()).extracting(Form::id).containsExactly("survey");
    }

    @Test
    void formsAreImportedInPathOrder(@TempDir Path dir) throws Exception {
        for (var name : List.of("m", "z", "a", "k", "b")) {
            write(dir, name + ".yml", name);
        }

        useCase.handle(List.of(dir.toString()));

        assertThat(saved()).extracting(Form::id).containsExactly("a", "b", "k", "m", "z");
    }

    private static final String DRAWING = """
            layout:
              type: HorizontalLayout
              content:
                - { type: FormField, id: comment }
            """;

    @Test
    void theUiFileWithTheFormsNameArrangesIt(@TempDir Path dir) throws Exception {
        write(dir, "drawn.form.yaml", "drawn");
        Files.writeString(dir.resolve("drawn.ui.yaml"), DRAWING);
        write(dir, "plain.form.yaml", "plain");
        // a UI of its own: none of this engine's business, a form with fields or not
        Files.writeString(dir.resolve("customers.ui.yaml"), "type: UI\nname: Customers\nfields: []\n");

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(result.errors()).isEmpty();
        assertThat(saved()).extracting(Form::id).containsExactly("drawn", "plain");
        assertThat(saved().get(0).layout()).contains("HorizontalLayout", "comment");
        assertThat(saved().get(1).layout()).isNull();
    }

    @Test
    void aFormFileOnlyDefinesAForm(@TempDir Path dir) throws Exception {
        write(dir, "looks.form.yaml", "looks");
        Files.writeString(dir.resolve("looks.form.yaml"), Files.readString(dir.resolve("looks.form.yaml")) + DRAWING);
        Files.writeString(dir.resolve("page.form.yaml"), DRAWING);
        write(dir, "wrong.form.yaml", "wrong");
        Files.writeString(dir.resolve("wrong.ui.yaml"), DRAWING.replace("comment", "gone"));

        var result = useCase.handle(List.of(dir.toString()));

        assertThat(saved()).isEmpty();
        assertThat(result.errors()).hasSize(3)
                .anySatisfy(e -> assertThat(e).startsWith("File looks.form.yaml").contains("looks.ui.yaml"))
                .anySatisfy(e -> assertThat(e).startsWith("File page.form.yaml").contains("needs 'name' and 'fields'"))
                .anySatisfy(e -> assertThat(e).startsWith("File wrong.form.yaml").contains("wrong.ui.yaml", "'gone'"));
    }
}
