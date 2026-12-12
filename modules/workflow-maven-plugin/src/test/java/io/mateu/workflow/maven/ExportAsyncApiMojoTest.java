package io.mateu.workflow.maven;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ExportAsyncApiMojoTest {

    @Test
    void writesOneDocumentPerWorkflowWithTheTaskInputs(@TempDir Path dir) throws Exception {
        var workflows = Files.createDirectories(dir.resolve("workflows"));
        var tasks = Files.createDirectories(dir.resolve("tasks"));
        Files.createDirectories(workflows.resolve("specs"));
        Files.writeString(workflows.resolve("specs/events.yaml"), "asyncapi: 3.0.0\ninfo: {title: x, version: '1'}\n");
        Files.writeString(workflows.resolve("bookings.ec.yaml"), """
                id: bookings
                name: Bookings
                version: 2
                steps:
                  - { id: start, type: START, name: Start }
                  - id: tell
                    type: PUBLISH_EVENT
                    name: Tell
                    event: { destination: bookings, type: com.acme.booking.confirmed, payload: { id: "${id}" } }
                  - { id: room, type: ACTION, name: Room, task: assign-room }
                """);
        Files.writeString(tasks.resolve("assign-room.ectask"), """
                id: assign-room
                version: 1
                topic: rooms
                input:
                  bookingId: { type: STRING, required: true }
                """);
        var mojo = new ExportAsyncApiMojo();
        mojo.workflowsDirectory = workflows.toFile();
        mojo.tasksDirectory = tasks.toFile();
        mojo.outputDirectory = dir.resolve("out").toFile();
        mojo.execute();

        assertThat(dir.resolve("out")).isDirectoryContaining("glob:**/bookings.asyncapi.yaml");
        assertThat(Files.list(dir.resolve("out")).count()).isEqualTo(1);
        var yaml = Files.readString(dir.resolve("out/bookings.asyncapi.yaml"));
        assertThat(yaml).contains("asyncapi: \"3.0.0\"").contains("com.acme.booking.confirmed")
                .contains("task.assign-room").contains("bookingId").contains("required:");
    }
}
