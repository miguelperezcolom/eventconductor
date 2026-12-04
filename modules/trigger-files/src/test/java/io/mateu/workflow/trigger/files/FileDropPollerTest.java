package io.mateu.workflow.trigger.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.trigger.files.FileDropProperties.Claim;
import io.mateu.workflow.trigger.files.FileDropProperties.Drop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileDropPollerTest {

    static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

    @TempDir Path dir;
    final List<InboundEvent> sent = new ArrayList<>();

    @BeforeEach
    void clock() {
        EngineClock.set(Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @AfterEach
    void reset() {
        EngineClock.reset();
    }

    private Drop drop() {
        var drop = new Drop();
        drop.setPath(dir.toString());
        drop.setPattern("*.csv");
        drop.setSettle(Duration.ofSeconds(5));
        return drop;
    }

    private Path file(String name, String content, Instant modified) throws Exception {
        var file = Files.writeString(dir.resolve(name), content);
        Files.setLastModifiedTime(file, FileTime.from(modified));
        return file;
    }

    private FileDropPoller poller(Drop drop) {
        return new FileDropPoller(Map.of("partner", drop), sent::add);
    }

    @Test
    void aSettledMatchingFileBecomesAnEventOldestFirst() throws Exception {
        file("b.csv", "bb", NOW.minusSeconds(60));
        file("a.csv", "a", NOW.minusSeconds(120));
        file("fresh.csv", "still writing", NOW.minusSeconds(1));
        file("notes.txt", "other", NOW.minusSeconds(60));
        file(".hidden.csv", "x", NOW.minusSeconds(60));
        Files.createDirectory(dir.resolve("dir.csv"));
        var drop = drop();
        drop.setLocation("inbox");

        assertThat(poller(drop).runOnce()).isEqualTo(2);

        assertThat(sent).extracting(InboundEvent::subject).containsExactly("a.csv", "b.csv");
        var event = sent.get(0);
        assertThat(event.destination()).isEqualTo("files");
        assertThat(event.type()).isEqualTo(FileDropPoller.EVENT_TYPE);
        assertThat(event.source()).isEqualTo("file-drop://partner");
        assertThat(event.id()).isEqualTo("a.csv:1:" + NOW.minusSeconds(120).toEpochMilli());
        var data = new ObjectMapper().readTree(event.data());
        assertThat(data.path("drop").asText()).isEqualTo("partner");
        assertThat(data.path("name").asText()).isEqualTo("a.csv");
        assertThat(data.path("size").asLong()).isEqualTo(1);
        assertThat(data.path("location").asText()).isEqualTo("inbox");
        assertThat(data.path("path").asText()).isEqualTo(dir.resolve("a.csv").toAbsolutePath().toString());
        assertThat(dir.resolve("a.csv")).as("claim: none leaves it").exists();
    }

    @Test
    void theSameFileSeenAgainIsTheSameEventAndAReplacedOneIsNew() throws Exception {
        file("a.csv", "a", NOW.minusSeconds(60));
        var poller = poller(drop());
        poller.runOnce();
        poller.runOnce();
        assertThat(sent).extracting(InboundEvent::id).containsOnly(sent.get(0).id());

        file("a.csv", "a new one", NOW.minusSeconds(30));
        poller.runOnce();
        assertThat(sent.get(2).id()).isNotEqualTo(sent.get(0).id());
    }

    @Test
    void claimMoveTakesTheFileOnceAndPutsItBackWhenTheEngineRefusesIt() throws Exception {
        file("a.csv", "a", NOW.minusSeconds(60));
        var drop = drop();
        drop.setClaim(Claim.MOVE);

        var failing = new FileDropPoller(Map.of("partner", drop), event -> { throw new IllegalStateException("engine down"); });
        assertThat(failing.runOnce()).isZero();
        assertThat(dir.resolve("a.csv")).as("put back for the next look").exists();

        var poller = poller(drop);
        assertThat(poller.runOnce()).isEqualTo(1);
        assertThat(poller.runOnce()).as("already claimed").isZero();
        assertThat(dir.resolve("a.csv")).doesNotExist();
        assertThat(dir.resolve("claimed").resolve("a.csv")).exists();
        assertThat(new ObjectMapper().readTree(sent.get(0).data()).path("path").asText())
                .isEqualTo(dir.resolve("claimed").resolve("a.csv").toAbsolutePath().toString());
    }

    @Test
    void maxPerPollAndAMissingDirectory() throws Exception {
        file("a.csv", "a", NOW.minusSeconds(60));
        file("b.csv", "b", NOW.minusSeconds(50));
        var drop = drop();
        drop.setMaxPerPoll(1);
        assertThat(poller(drop).runOnce()).isEqualTo(1);

        var gone = drop();
        gone.setPath(dir.resolve("not-mounted").toString());
        assertThat(poller(gone).runOnce()).isZero();
    }

    @Test
    void theLoopLooksAtADropOnlyWhenItIsDue() throws Exception {
        file("a.csv", "a", NOW.minusSeconds(60));
        var drop = drop();
        drop.setEvery(Duration.ofMinutes(1));
        var poller = poller(drop);

        poller.tick();
        file("b.csv", "b", NOW.minusSeconds(60));
        poller.tick();
        assertThat(sent).hasSize(1);

        EngineClock.set(Clock.fixed(NOW.plusSeconds(61), ZoneOffset.UTC));
        poller.tick();
        assertThat(sent).extracting(InboundEvent::subject).containsExactly("a.csv", "a.csv", "b.csv");
    }

    @Test
    void theBackgroundLoopStartsAndStops() throws Exception {
        file("a.csv", "a", NOW.minusSeconds(60));
        try (var poller = poller(drop())) {
            poller.start();
            poller.start();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !sent.isEmpty());
        }
        try (var none = new FileDropPoller(Map.of(), sent::add)) {
            none.start(); // nothing to watch: no thread
            assertThat(none.names()).isEmpty();
        }
    }

    @Test
    void misconfigurationStopsTheStartup() {
        var noPath = drop();
        noPath.setPath(" ");
        assertThatThrownBy(() -> poller(noPath)).hasMessageContaining("path is required");

        var noDestination = drop();
        noDestination.setDestination("");
        assertThatThrownBy(() -> poller(noDestination)).hasMessageContaining("destination is required");

        var badClaimed = drop();
        badClaimed.setClaim(Claim.MOVE);
        badClaimed.setClaimed("../elsewhere");
        assertThatThrownBy(() -> poller(badClaimed)).hasMessageContaining("plain sub-directory");

        var badGlob = drop();
        badGlob.setPattern("[");
        assertThatThrownBy(() -> poller(badGlob)).hasMessageContaining("not a glob");
    }
}
