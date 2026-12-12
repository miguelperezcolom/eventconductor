package io.mateu.workflow.maven;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.maven.plugin.MojoFailureException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GenerateWorkerMojoTest {

    @TempDir
    Path work;

    private GenerateWorkerMojo mojo;

    @BeforeEach
    void setUp() throws Exception {
        var contract = work.resolve("hold-room.ectask.yaml");
        Files.writeString(contract, """
                id: hold-room
                version: 1
                group: rooms
                topic: rooms
                input:
                  guests:
                    type: integer
                    required: true
                output:
                  reference:
                    type: string
                """);
        mojo = new GenerateWorkerMojo();
        set("contract", contract.toFile());
        set("outputDirectory", work.resolve("out").toFile());
    }

    private void set(String field, Object value) throws Exception {
        Field f = GenerateWorkerMojo.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(mojo, value);
    }

    @Test
    void writes_the_project_copying_the_contract_as_it_is() throws Exception {
        set("target", "python");
        mojo.execute();

        assertThat(work.resolve("out/hold_room/contract.py")).exists();
        assertThat(work.resolve("out/tasks/hold-room.ectask.yaml")).hasContent(Files.readString(work.resolve("hold-room.ectask.yaml")));
    }

    @Test
    void running_it_again_rewrites_generated_files_and_keeps_the_developers() throws Exception {
        set("target", "java-http");
        mojo.execute();
        var handler = work.resolve("out/src/main/java/com/example/rooms/HoldRoomHandler.java");
        var generated = work.resolve("out/src/main/java/com/example/rooms/generated/HoldRoomV1Task.java");
        Files.writeString(handler, "// my code\n");
        Files.writeString(generated, "// edited\n");

        mojo.execute();

        assertThat(handler).hasContent("// my code");
        assertThat(Files.readString(generated)).contains("interface HoldRoomV1Task");

        set("force", true);
        mojo.execute();
        assertThat(Files.readString(handler)).contains("class HoldRoomHandler");
    }

    @Test
    void an_unknown_target_is_refused_with_the_known_ones() throws Exception {
        set("target", "cobol");
        assertThatThrownBy(mojo::execute).isInstanceOf(MojoFailureException.class).hasMessageContaining("typescript");
    }
}
