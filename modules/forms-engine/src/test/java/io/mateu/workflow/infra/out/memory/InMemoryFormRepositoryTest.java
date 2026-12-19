package io.mateu.workflow.infra.out.memory;

import io.mateu.workflow.domain.Form;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryFormRepositoryTest {

    private final InMemoryFormRepository repo = new InMemoryFormRepository();

    private Form form(String id) {
        return new Form(id, "Form " + id, "Description", List.of(new io.mateu.workflow.domain.Field("decision", "Decision",
                io.mateu.uidl.data.FieldDataType.string, io.mateu.uidl.data.FieldStereotype.regular, false, null)));
    }

    @Test
    void savesAndFindsById() {
        repo.save(form("f-1"));
        assertThat(repo.findById("f-1")).isPresent();
    }

    @Test
    void findByIdReturnsEmptyForUnknown() {
        assertThat(repo.findById("missing")).isEmpty();
    }

    @Test
    void findAllReturnsAll() {
        repo.save(form("1"));
        repo.save(form("2"));
        repo.save(form("3"));
        assertThat(repo.findAll()).hasSize(3);
    }

    @Test
    void deleteAllByIdRemovesEntries() {
        repo.save(form("1"));
        repo.save(form("2"));
        repo.deleteAllById(List.of("1", "2"));
        assertThat(repo.findAll()).isEmpty();
    }

    @Test
    void saveReturnsId() {
        String id = repo.save(form("f-99"));
        assertThat(id).isEqualTo("f-99");
    }

    @Test
    void updateOverwritesPreviousEntry() {
        repo.save(form("f-1"));
        var updated = new Form("f-1", "Updated", "new desc", form("f-1").fields());
        repo.save(updated);
        assertThat(repo.findById("f-1").get().name()).isEqualTo("Updated");
    }

    /**
     * What the schema refuses is refused here as in a database — this is the default store, and an import,
     * the editor and the catalogue page all save through it. Nothing invalid is kept.
     */
    @Test
    void aFormTheSchemaRefusesIsNotStored() {
        var field = new io.mateu.workflow.domain.Field("decision", "Decision",
                io.mateu.uidl.data.FieldDataType.string, io.mateu.uidl.data.FieldStereotype.regular, false, null);
        var script = new io.mateu.workflow.domain.Field("logo", "Logo", null, null, false, null, List.of(), null, false,
                "image", null, null, null, null, null, "javascript:alert(1)");
        var handler = new io.mateu.workflow.domain.Field("stars", null, null, null, false, null, List.of(), null, false,
                "component", null, null, null, "star-rating", java.util.Map.of("onclick", "alert(1)"), null);

        for (var invalid : List.of(new Form("dup", "Two fields, one id", null, List.of(field, field)),
                new Form("img", "A script for an image", null, List.of(field, script)),
                new Form("on", "A component with a handler", null, List.of(field, handler)))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> repo.save(invalid))
                    .as(invalid.name()).isInstanceOf(RuntimeException.class);
        }
        assertThat(repo.findAll()).isEmpty();
    }
}
