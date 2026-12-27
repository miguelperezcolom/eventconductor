package io.mateu.workflow.e2e;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.trigger.files.FileDropPoller;
import io.mateu.workflow.trigger.files.FileDropProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.mateu.workflow.e2e.support.TestWorker.succeed;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What a file drop owes each file, through the real engine: a process of its own, whatever else is in the drop.
 */
class FileDropHandOverE2eTest extends AbstractE2eTest {

    @TempDir Path dir;
    @Autowired InboundEventService inbound;
    @Autowired WorkflowDefinitionRepository definitions;
    String wf;
    final FileDropProperties.Drop drop = new FileDropProperties.Drop(); // defaults: every 30 s, 100 per look, claim none

    @BeforeEach
    void setUp() throws Exception {
        wf = "drop-hand-over-" + UUID.randomUUID().toString().substring(0, 8);
        definitions.save(new YAMLMapper().findAndRegisterModules().readValue("""
                id: %1$s
                name: Files of a partner
                version: 1
                triggers:
                  - id: t
                    destination: %1$s
                    type: eventconductor.file.arrived
                    businessKey: "%1$s-${data.name}-${data.size}"
                    variables: { path: "${data.path}" }
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: own-read, type: ACTION, name: Read, preconditionStepId: start }
                  - { id: end, type: END, name: End, preconditionStepId: own-read }
                """.formatted(wf), WorkflowDefinition.class));
        drop.setPath(dir.toString());
        drop.setDestination(wf);
        worker.on("own-read", succeed());
    }

    FileDropPoller poller() {
        return new FileDropPoller(Map.of("partner", drop), inbound::receive);
    }

    void file(String name, String content, int secondsAgo) throws Exception {
        var file = Files.writeString(dir.resolve(name), content);
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(secondsAgo)));
    }

    boolean started(String name, int size) {
        return processRepository.findByBusinessKey(wf + "-" + name + "-" + size).isPresent();
    }

    private void withFilesThatStay(int staying) throws Exception {
        for (int i = 0; i < staying; i++) {
            file("done-%03d.csv".formatted(i), "x", 3600 - i);
        }
        var poller = poller();
        poller.runOnce();
        assertThat(started("done-000.csv", 1)).isTrue();
        file("new.csv", "xy", 60);
        for (int look = 0; look < 10; look++) {
            poller.runOnce();
        }
        assertThat(started("new.csv", 2)).as("the file that arrived after " + staying + " others starts its process").isTrue();
    }

    @Test
    void aNewFileStartsWith99FilesInTheDrop() throws Exception {
        withFilesThatStay(99);
    }

    @Test
    void aNewFileStartsWith100FilesAlreadyHandledInTheDrop() throws Exception {
        withFilesThatStay(100);
    }

    /** claim: move. The partner sends orders.csv again before the first process has read its file. */
    private List<String> readBy(String first, String second) throws Exception {
        drop.setClaim(FileDropProperties.Claim.MOVE);
        var waiting = new ArrayList<io.mateu.workflow.dtos.events.integration.TaskExecutionRequested>();
        worker.on("own-read", (request, callback, invocation) -> waiting.add(request));
        var poller = poller();
        file(first, "order 1", 60);
        poller.runOnce();
        file(second, "order 2 ", 60);
        poller.runOnce();
        assertThat(waiting).as("a process for each file").hasSize(2);
        var read = new ArrayList<String>();
        for (var task : waiting) {
            var path = task.variables().stream().filter(v -> v.name().equals("path")).findFirst().orElseThrow().value();
            read.add(Files.readString(Path.of(path)));
        }
        return read;
    }

    @Test
    void twoClaimedFilesOfDifferentNameAreBothRead() throws Exception {
        assertThat(readBy("orders-1.csv", "orders-2.csv")).containsExactly("order 1", "order 2 ");
    }

    @Test
    void aClaimedFileIsNotReplacedByTheNextOneOfTheSameName() throws Exception {
        assertThat(readBy("orders.csv", "orders.csv")).containsExactly("order 1", "order 2 ");
    }

    /** A definition of the same destination that takes no events for now, and whose filter is for another drop. */
    @Test
    void aFileNobodyWantsStaysClaimedWhenAnotherDropsTriggerIsOff() throws Exception {
        definitions.save(new YAMLMapper().findAndRegisterModules().readValue("""
                id: %1$s-off
                name: Another partner, disabled
                version: 1
                status: DISABLED
                triggers:
                  - { id: t, destination: %1$s-shared, type: eventconductor.file.arrived, filter: "data.drop == 'another'" }
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: end, type: END, name: End, preconditionStepId: start }
                """.formatted(wf), WorkflowDefinition.class));
        drop.setDestination(wf + "-shared");
        drop.setClaim(FileDropProperties.Claim.MOVE);
        file("a.csv", "x", 60);
        var poller = poller();

        assertThat(poller.runOnce()).isEqualTo(1);
        assertThat(poller.runOnce()).as("it is not sent again").isZero();
        assertThat(dir.resolve("claimed").resolve("a.csv")).exists();
    }

    /** One file whose event the engine refuses (here, a key over 255 characters) must not hold back the ones behind it. */
    @Test
    void oneFileTheEngineRefusesDoesNotStopTheOthers() throws Exception {
        file("y".repeat(245) + ".csv", "x", 3600);
        file("next.csv", "xy", 60);
        var poller = poller();
        for (int look = 0; look < 5; look++) {
            poller.runOnce();
        }
        assertThat(started("next.csv", 2)).isTrue();
    }
}
