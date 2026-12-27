package io.mateu.workflow.trigger.files;

import com.fasterxml.jackson.databind.JsonNode;
import io.mateu.workflow.domain.aggregates.EventReceipt;
import io.mateu.workflow.application.services.InboundEventService;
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
    /** The engine's receipts: the ids of the events that started a process. */
    final java.util.Set<String> started = java.util.concurrent.ConcurrentHashMap.newKeySet();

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
        return new FileDropPoller(Map.of("partner", drop), this::receive);
    }

    /** The engine as a trigger that takes every file: it starts a process for an event once, whoever sends it. */
    private InboundEventService.Result receive(InboundEvent event) {
        sent.add(event);
        return started.add(event.id()) ? result(event, EventReceipt.Outcome.STARTED)
                : new InboundEventService.Result(event.destination(), event.id(), event.source(), List.of(), List.of("trigger:wf/t"));
    }

    private static InboundEventService.Result result(InboundEvent event, EventReceipt.Outcome outcome) {
        return new InboundEventService.Result(event.destination(), event.id(), event.source(), List.of(new EventReceipt(
                "k-" + event.id(), "trigger:wf/t", EventReceipt.Kind.TRIGGER, event.destination(), event.type(), event.source(),
                event.id(), outcome, "wf", "t", null, null, null, null, null, NOW)), List.of());
    }

    private static JsonNode data(InboundEvent event) {
        try {
            return new ObjectMapper().readTree(event.data());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void later(Duration duration) {
        EngineClock.set(Clock.fixed(EngineClock.instant().plus(duration), ZoneOffset.UTC));
    }

    private List<String> in(String directory) throws Exception {
        try (var files = Files.list(dir.resolve(directory))) {
            return files.filter(Files::isRegularFile).map(p -> p.getFileName().toString()).sorted().toList();
        }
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
        assertThat(sent).extracting(InboundEvent::subject).as("the new one first").containsExactly("a.csv", "b.csv", "a.csv");
    }

    @Test
    void theBackgroundLoopStartsAndStops() throws Exception {
        file("a.csv", "a", NOW.minusSeconds(60));
        try (var poller = poller(drop())) {
            poller.start();
            poller.start();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> !sent.isEmpty());
        }
        try (var none = new FileDropPoller(Map.of(), this::receive)) {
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

    /** The partner sends a file of the same name again before the first one has been read: two files, both kept. */
    @Test
    void aClaimedFileIsNotReplacedByTheNextOneOfItsName() throws Exception {
        var drop = drop();
        drop.setClaim(Claim.MOVE);
        var poller = poller(drop);
        for (var content : List.of("order 1", "order 2", "order 3")) {
            file("orders.csv", content, NOW.minusSeconds(60 - sent.size()));
            poller.runOnce();
        }

        assertThat(sent).hasSize(3);
        assertThat(sent).extracting(e -> data(e).path("originalName").asText()).containsOnly("orders.csv");
        assertThat(sent).extracting(e -> Files.readString(Path.of(data(e).path("path").asText())))
                .containsExactly("order 1", "order 2", "order 3");
        assertThat(sent).extracting(e -> data(e).path("name").asText()).as("the one to read it by in claimed/").containsExactly("orders.csv",
                "orders-20261201095901000.csv", "orders-20261201095902000.csv");
        assertThat(in("claimed")).as("and no note is left").hasSize(3).noneMatch(name -> name.startsWith("."));
    }

    /** The engine is down while the partner sends the next file of the same name: putting the first back would replace it. */
    @Test
    void aFileIsNotPutBackOverTheNextOneOfItsName() throws Exception {
        file("orders.csv", "order 1", NOW.minusSeconds(60));
        var drop = drop();
        drop.setClaim(Claim.MOVE);
        new FileDropPoller(Map.of("partner", drop), event -> {
            try {
                file("orders.csv", "order 2", NOW.minusSeconds(30));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            throw new IllegalStateException("engine down");
        }).runOnce();
        assertThat(dir.resolve("orders.csv")).hasContent("order 2");

        later(Duration.ofMinutes(2));
        poller(drop).runOnce();

        assertThat(sent).extracting(e -> Files.readString(Path.of(data(e).path("path").asText())))
                .containsExactly("order 1", "order 2");
    }

    /** A node that dies once it has moved the file and before the engine has it: another node hands it over, once. */
    @Test
    void aFileWhoseNodeDiedBeforeHandingItOverIsHandedOverByAnother() throws Exception {
        file("orders.csv", "order 1", NOW.minusSeconds(60));
        var drop = drop();
        drop.setClaim(Claim.MOVE);
        dies(drop, event -> { });
        assertThat(in("claimed")).contains("orders.csv");

        var other = poller(drop);
        assertThat(other.runOnce()).as("it may still be at work").isZero();
        later(Duration.ofMinutes(2));
        assertThat(other.runOnce()).isEqualTo(1);
        assertThat(Files.readString(Path.of(data(sent.getFirst()).path("path").asText()))).isEqualTo("order 1");
        later(Duration.ofMinutes(2));
        assertThat(other.runOnce()).isZero();
        assertThat(in("claimed")).containsExactly("orders.csv");
    }

    /** It died just after instead: the event it is given again is the same one, so nothing starts twice. */
    @Test
    void aFileWhoseNodeDiedAfterHandingItOverStartsOneProcess() throws Exception {
        file("orders.csv", "order 1", NOW.minusSeconds(60));
        var drop = drop();
        drop.setClaim(Claim.MOVE);
        dies(drop, this::receive);

        later(Duration.ofMinutes(2));
        poller(drop).runOnce();
        poller(drop).runOnce();

        assertThat(sent).hasSize(2);
        assertThat(sent.get(0)).isEqualTo(sent.get(1));
        assertThat(started).hasSize(1);
    }

    /** A node that stops for good inside the engine's call: an Error goes past everything that would tidy up. */
    private void dies(Drop drop, java.util.function.Consumer<InboundEvent> before) {
        assertThatThrownBy(() -> new FileDropPoller(Map.of("partner", drop), event -> {
            before.accept(event);
            throw new StackOverflowError("the node dies here");
        }).runOnce()).isInstanceOf(StackOverflowError.class);
    }

    @Test
    void severalNodesClaimEveryFileOnce() throws Exception {
        var drop = drop();
        drop.setClaim(Claim.MOVE);
        drop.setMaxPerPoll(500);
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < 60; i++) {
                file("orders-" + i + ".csv", "round " + round + " file " + i, NOW.minusSeconds(100 - round));
            }
            var handed = new java.util.concurrent.ConcurrentLinkedQueue<InboundEvent>();
            var nodes = java.util.concurrent.Executors.newFixedThreadPool(4);
            var looks = new ArrayList<java.util.concurrent.Callable<Integer>>();
            for (int node = 0; node < 4; node++) {
                looks.add(() -> new FileDropPoller(Map.of("partner", drop), event -> {
                    handed.add(event);
                    return result(event, EventReceipt.Outcome.STARTED);
                }).runOnce());
            }
            for (var look : nodes.invokeAll(looks)) {
                look.get();
            }
            nodes.shutdown();
            assertThat(handed).extracting(InboundEvent::id).hasSize(60).doesNotHaveDuplicates();
            for (var event : handed) {
                var number = data(event).path("originalName").asText().replaceAll("\\D", "");
                assertThat(Path.of(data(event).path("path").asText())).hasContent("round " + round + " file " + number);
            }
        }
        assertThat(in("claimed")).hasSize(180).noneMatch(name -> name.startsWith("."));
    }

    /** Files the engine already has and that stay in the drop do not use up maxPerPoll, for a node just started either. */
    @Test
    void filesAlreadyTakenDoNotKeepANewOneWaiting() throws Exception {
        var drop = drop();
        drop.setMaxPerPoll(3);
        for (int i = 0; i < 10; i++) {
            file("done-" + i + ".csv", "x", NOW.minusSeconds(600 - i));
        }
        var poller = poller(drop);
        for (int look = 0; look < 4; look++) {
            poller.runOnce();
        }
        assertThat(started).hasSize(10);

        file("new-1.csv", "x", NOW.minusSeconds(60));
        poller.runOnce();
        assertThat(started).as("the same node").hasSize(11);

        file("new-2.csv", "x", NOW.minusSeconds(50));
        poller(drop).runOnce();
        assertThat(started).as("a node that starts afresh").hasSize(12);
    }

    /** Neither do files no trigger wants, which the engine has no receipt of. */
    @Test
    void filesNobodyTakesDoNotKeepANewOneWaiting() throws Exception {
        var drop = drop();
        drop.setMaxPerPoll(3);
        for (int i = 0; i < 10; i++) {
            file("other-" + i + ".csv", "x", NOW.minusSeconds(600 - i));
        }
        file("wanted.csv", "x", NOW.minusSeconds(60));
        var poller = new FileDropPoller(Map.of("partner", drop), event -> event.subject().equals("wanted.csv") ? receive(event)
                : new InboundEventService.Result(event.destination(), event.id(), event.source(), List.of(), List.of()));
        for (int look = 0; look < 4; look++) {
            poller.runOnce();
        }
        assertThat(started).hasSize(1);
    }

    /** A file the engine refuses goes back to the drop, lets the others by and is tried again less and less often. */
    @Test
    void aRefusedFileDoesNotStopTheOthersAndWaitsLongerEachTime() throws Exception {
        file("bad.csv", "x", NOW.minusSeconds(120));
        file("good.csv", "x", NOW.minusSeconds(60));
        var drop = drop();
        drop.setClaim(Claim.MOVE);
        var refusals = new java.util.concurrent.atomic.AtomicInteger();
        var poller = new FileDropPoller(Map.of("partner", drop), event -> {
            if (event.subject().equals("bad.csv")) {
                refusals.incrementAndGet();
                return result(event, EventReceipt.Outcome.ERROR);
            }
            return receive(event);
        });
        for (int look = 0; look < 120; look++) { // an hour, every 30 s
            poller.runOnce();
            later(drop.getEvery());
        }
        assertThat(started).hasSize(1);
        assertThat(refusals.get()).isBetween(5, 12);
        assertThat(dir.resolve("bad.csv")).exists();
        assertThat(in("claimed")).containsExactly("good.csv");
    }

    /** One that fails for a reason of its own, however often: the look ends there, but the next ones start elsewhere. */
    @Test
    void aFileWhoseHandOverFailsGoesBehindTheOthers() throws Exception {
        file("bad.csv", "x", NOW.minusSeconds(120));
        file("good.csv", "x", NOW.minusSeconds(60));
        var poller = new FileDropPoller(Map.of("partner", drop()), event -> {
            if (event.subject().equals("bad.csv")) {
                throw new IllegalStateException("fails every time");
            }
            return receive(event);
        });
        poller.runOnce();
        poller.runOnce();
        assertThat(started).hasSize(1);
    }

    /** Claimed while its trigger is paused, a file would never start anything: it waits in the drop. */
    @Test
    void aFileWhoseTriggerIsPausedWaitsInTheDrop() throws Exception {
        file("a.csv", "x", NOW.minusSeconds(60));
        var drop = drop();
        drop.setClaim(Claim.MOVE);
        var paused = new java.util.concurrent.atomic.AtomicBoolean(true);
        var poller = new FileDropPoller(Map.of("partner", drop), event -> paused.get()
                ? new InboundEventService.Result(event.destination(), event.id(), event.source(), List.of(), List.of(), true)
                : receive(event));
        poller.runOnce();
        assertThat(dir.resolve("a.csv")).exists();
        paused.set(false);
        poller.runOnce();
        assertThat(started).hasSize(1);
        assertThat(dir.resolve("claimed").resolve("a.csv")).exists();
    }

    @Test
    void aNameAtTheFileSystemsLimitStillFitsWhenItIsMadeUnique() {
        var name = "y".repeat(251) + ".csv";
        assertThat(Claims.candidateName(name, NOW, 0)).isEqualTo(name);
        assertThat(Claims.candidateName(name, NOW, 1)).hasSize(255).endsWith("-20261201100000000.csv");
        assertThat(Claims.candidateName("orders.csv.gz", NOW, 2)).isEqualTo("orders-20261201100000000-2.csv.gz");
        assertThat(Claims.candidateName("orders", NOW, 1)).isEqualTo("orders-20261201100000000");
    }
}
