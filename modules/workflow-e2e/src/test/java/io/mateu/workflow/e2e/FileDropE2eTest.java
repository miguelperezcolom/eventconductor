package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.trigger.files.FileDropPoller;
import io.mateu.workflow.trigger.files.FileDropProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * trigger-files end to end: a settled file in a watched directory reaches the real engine as an
 * {@code eventconductor.file.arrived} event and starts one process through an ordinary trigger; seen again
 * on the next look it is a duplicate (the engine's receipts), so no second process starts.
 */
class FileDropE2eTest extends AbstractE2eTest {

    @TempDir Path dir;
    @Autowired InboundEventService inbound;

    @Test
    void aDroppedFileStartsOneProcess() throws Exception {
        worker.on("handle", TestWorker.succeed());
        var file = Files.writeString(dir.resolve("orders-7.csv"), "id\n1\n");
        Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(60)));
        var drop = new FileDropProperties.Drop();
        drop.setPath(dir.toString());
        drop.setPattern("*.csv");
        drop.setDestination("e2e-files");
        drop.setSettle(Duration.ofSeconds(5));
        var poller = new FileDropPoller(Map.of("e2e-partner", drop), inbound::receive);

        assertThat(poller.runOnce()).isEqualTo(1);
        assertThat(poller.runOnce()).as("handed over again, but a duplicate").isEqualTo(1);

        var process = process("drop-orders-7.csv");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("fileName", "orders-7.csv"),
                        org.assertj.core.groups.Tuple.tuple("size", "5"));
        assertThat(worker.invocationsOf("handle")).isEqualTo(1);
    }
}
