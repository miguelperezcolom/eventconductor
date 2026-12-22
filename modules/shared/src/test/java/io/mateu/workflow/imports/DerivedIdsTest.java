package io.mateu.workflow.imports;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The id a file gets when it declares none.
 *
 * <p>The property under test is the one the old random UUID lacked: the same file gives the same id
 * next time. Everything else here is about not taking an id that belongs to somebody else.
 */
class DerivedIdsTest {

    @Test
    void the_id_is_the_path_relative_to_the_scan_root(@TempDir Path root) {
        assertThat(DerivedIds.forFile(root, root.resolve("onboarding.ec"))).isEqualTo("onboarding");
        assertThat(DerivedIds.forFile(root, root.resolve("sagas/onboarding.ec")))
                .isEqualTo("sagas.onboarding");
        assertThat(DerivedIds.forFile(root, root.resolve("a/b/c/deep.json"))).isEqualTo("a.b.c.deep");
    }

    @Test
    void the_editors_double_extension_is_one_extension() {
        var root = Path.of("/repo");
        // What the plugins write. onboarding.yml.ec is one file, not a file called onboarding.yml.
        assertThat(DerivedIds.forFile(root, Path.of("/repo/onboarding.yml.ec"))).isEqualTo("onboarding");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/checkin.ecform"))).isEqualTo("checkin");
    }

    @Test
    void the_compound_workflow_suffixes_are_one_extension() {
        var root = Path.of("/repo");
        // order.workflow.yaml is a workflow called order — not one called order.workflow.
        assertThat(DerivedIds.forFile(root, Path.of("/repo/order.workflow.yaml"))).isEqualTo("order");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/order.workflow.yml"))).isEqualTo("order");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/order.ec.yaml"))).isEqualTo("order");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/order.ec.yml"))).isEqualTo("order");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/sagas/order.workflow.yaml")))
                .isEqualTo("sagas.order");
        // A file that is only called "workflow" keeps that name, in the root or in a directory.
        assertThat(DerivedIds.forFile(root, Path.of("/repo/workflow.yaml"))).isEqualTo("workflow");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/sagas/workflow.yaml"))).isEqualTo("sagas.workflow");
        // And a version in the name is still part of it.
        assertThat(DerivedIds.forFile(root, Path.of("/repo/order.v2.workflow.yaml"))).isEqualTo("order.v2");
    }

    @Test
    void the_form_suffix_is_one_extension() {
        var root = Path.of("/repo");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/checkin.form.yaml"))).isEqualTo("checkin");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/desk/checkin.form.yml"))).isEqualTo("desk.checkin");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/form.yaml"))).isEqualTo("form");
        assertThat(DerivedIds.forFile(root, Path.of("/repo/desk/form.yaml"))).isEqualTo("desk.form");
    }

    @Test
    void a_suffix_that_is_not_an_extension_is_part_of_the_name() {
        // The author put the version in the file name on purpose; it is part of what identifies it.
        assertThat(DerivedIds.forFile(Path.of("/repo"), Path.of("/repo/order.v2.ec")))
                .isEqualTo("order.v2");
    }

    @Test
    void the_same_file_gives_the_same_id_every_time() {
        var root = Path.of("/repo");
        var file = Path.of("/repo/sagas/onboarding.ec");

        // The whole point. A random UUID here is what made an import unable to find what the
        // previous import had created from this very file.
        assertThat(DerivedIds.forFile(root, file)).isEqualTo(DerivedIds.forFile(root, file));
    }

    @Test
    void it_reads_the_ids_the_scan_declares_before_anything_is_imported(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("sagas"));
        Files.writeString(root.resolve("sagas/onboarding.ec"), "{\"id\":\"declared-elsewhere\"}");
        Files.writeString(root.resolve("nameless.ec"), "{\"name\":\"no id here\"}");
        Files.writeString(root.resolve("notes.md"), "not a definition");

        var declared = DerivedIds.declaredUnder(root, path -> path.toString().endsWith(".ec"),
                file -> new com.fasterxml.jackson.databind.ObjectMapper().readTree(file.toFile()));

        assertThat(declared).containsExactly("declared-elsewhere");
    }

    @Test
    void a_file_it_cannot_read_is_left_to_the_import_to_report(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("broken.ec"), "{ this is not json");
        Files.writeString(root.resolve("fine.ec"), "{\"id\":\"fine\"}");

        var declared = DerivedIds.declaredUnder(root, path -> path.toString().endsWith(".ec"),
                file -> new com.fasterxml.jackson.databind.ObjectMapper().readTree(file.toFile()));

        // Not this pass's problem: the import pass reports it with the file name and the reason.
        assertThat(declared).containsExactly("fine");
    }

    @Test
    void a_derived_id_never_takes_one_that_is_already_spoken_for() {
        assertThatThrownBy(() ->
                DerivedIds.refuseIfTaken("sagas.onboarding", Set.of("sagas.onboarding"), Set.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("sagas.onboarding")
                .hasMessageContaining("give this file an explicit id");

        assertThatThrownBy(() ->
                DerivedIds.refuseIfTaken("sagas.onboarding", Set.of(), Set.of("sagas.onboarding")))
                .isInstanceOf(IllegalStateException.class);

        assertThatCode(() -> DerivedIds.refuseIfTaken("sagas.onboarding", Set.of("other"), Set.of("another")))
                .doesNotThrowAnyException();
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    @Test
    void the_files_of_an_import_come_in_path_order(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("sagas"));
        for (var name : java.util.List.of("m.json", "sagas/b.json", "a.json", "z.json", "notes.txt")) {
            Files.writeString(root.resolve(name), "{}");
        }

        assertThat(DerivedIds.filesUnder(root, file -> file.toString().endsWith(".json")))
                .containsExactly(root.resolve("a.json"), root.resolve("m.json"), root.resolve("sagas/b.json"),
                        root.resolve("z.json"));
    }

    @Test
    void an_id_two_files_declare_refuses_both_and_names_the_other(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("old"));
        Files.writeString(root.resolve("order.json"), "{\"id\": \"order\", \"name\": \"Order\"}");
        Files.writeString(root.resolve("old/order.json"), "{\"id\": \"order\", \"name\": \"Order, before\"}");
        Files.writeString(root.resolve("invoice.json"), "{\"id\": \"invoice\", \"name\": \"Invoice\"}");
        // Not a definition of this kind (no name), and one that cannot be read: neither claims the id.
        Files.writeString(root.resolve("package.json"), "{\"id\": \"order\"}");
        Files.writeString(root.resolve("broken.json"), "{ \"id\": \"order\", ");
        var files = DerivedIds.filesUnder(root, file -> file.toString().endsWith(".json"));

        var refused = DerivedIds.declaredTwice(root, files, file -> JSON.readTree(file.toFile()), node -> node.has("name"));

        assertThat(refused).containsOnlyKeys(root.resolve("order.json"), root.resolve("old/order.json"));
        assertThat(refused.get(root.resolve("order.json"))).contains("the id 'order'")
                .contains(Path.of("old", "order.json").toString()).contains("none of them was imported");
        assertThat(refused.get(root.resolve("old/order.json"))).contains("which order.json declares too");
    }
}
