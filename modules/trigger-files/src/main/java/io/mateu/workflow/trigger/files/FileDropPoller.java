package io.mateu.workflow.trigger.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.trigger.files.FileDropProperties.Claim;
import io.mateu.workflow.trigger.files.FileDropProperties.Drop;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Looks at each drop when it is due and hands every settled file to the engine as an
 * {@code eventconductor.file.arrived} event. A {@link SchedulerPass}, so the {@code workflow-test} kit
 * drives it with its clock like any engine job.
 *
 * <p>Exactly-once per file comes from the engine's receipts: the event's source is
 * {@code file-drop://<drop>} and its id {@code <name>:<size>:<modified millis>}, so the same file seen
 * on the next look is a duplicate, and a file replaced by a new one of the same name is new.
 */
public class FileDropPoller implements SchedulerPass, AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(FileDropPoller.class);

    public static final String EVENT_TYPE = "eventconductor.file.arrived";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long TICK_MILLIS = 1000;

    private final Map<String, Drop> drops;
    private final Consumer<InboundEvent> engine;
    private final Map<String, Instant> nextDue = new ConcurrentHashMap<>();
    private ScheduledExecutorService loop;

    public FileDropPoller(Map<String, Drop> drops, Consumer<InboundEvent> engine) {
        this.drops = new LinkedHashMap<>(drops == null ? Map.of() : drops);
        this.engine = engine;
        this.drops.forEach((name, drop) -> {
            if (drop.getPath() == null || drop.getPath().isBlank()) {
                throw new IllegalArgumentException("workflow.files.drops." + name + ".path is required");
            }
            if (drop.getDestination() == null || drop.getDestination().isBlank()) {
                throw new IllegalArgumentException("workflow.files.drops." + name + ".destination is required");
            }
            if (drop.getClaim() == Claim.MOVE && (drop.getClaimed() == null
                    || !drop.getClaimed().matches("[A-Za-z0-9_\\-]+"))) {
                throw new IllegalArgumentException("workflow.files.drops." + name
                        + ".claimed must be a plain sub-directory name");
            }
            matcher(name, drop); // a bad glob fails the startup
        });
    }

    /** Starts the background loop (unless there are no drops). */
    public void start() {
        if (drops.isEmpty() || loop != null) {
            return;
        }
        loop = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "file-drops");
            thread.setDaemon(true);
            return thread;
        });
        loop.scheduleWithFixedDelay(this::tick, TICK_MILLIS, TICK_MILLIS, TimeUnit.MILLISECONDS);
        log.info("Watching file drops {}", drops.keySet());
    }

    @Override
    public void close() {
        if (loop != null) {
            loop.shutdownNow();
        }
    }

    /** One look at every drop that is due. */
    void tick() {
        var now = EngineClock.instant();
        drops.forEach((name, drop) -> {
            var due = nextDue.get(name);
            if (due == null || !now.isBefore(due)) {
                nextDue.put(name, now.plus(drop.getEvery()));
                pollQuietly(name, drop);
            }
        });
    }

    /** One look at every drop, due or not, on the calling thread. */
    @Override
    public int runOnce() {
        int sent = 0;
        for (var entry : drops.entrySet()) {
            sent += pollQuietly(entry.getKey(), entry.getValue());
        }
        return sent;
    }

    private int pollQuietly(String name, Drop drop) {
        try {
            return poll(name, drop);
        } catch (RuntimeException | IOException e) {
            log.warn("Could not look at file drop '{}' ({}); will try again", name, drop.getPath(), e);
            return 0;
        }
    }

    /** @return how many files were handed to the engine */
    int poll(String name, Drop drop) throws IOException {
        var dir = Path.of(drop.getPath());
        if (!Files.isDirectory(dir)) {
            log.debug("File drop '{}': {} is not a directory (yet)", name, dir);
            return 0;
        }
        var matcher = matcher(name, drop);
        var settledBefore = EngineClock.instant().minus(drop.getSettle());
        var ready = new ArrayList<Candidate>();
        try (var files = Files.list(dir)) {
            for (var file : (Iterable<Path>) files::iterator) {
                var fileName = file.getFileName().toString();
                if (fileName.startsWith(".") || !matcher.matches(file.getFileName())) {
                    continue;
                }
                BasicFileAttributes attributes;
                try {
                    attributes = Files.readAttributes(file, BasicFileAttributes.class);
                } catch (NoSuchFileException gone) {
                    continue;
                }
                if (!attributes.isRegularFile()) {
                    continue;
                }
                var modified = attributes.lastModifiedTime().toInstant();
                if (modified.isAfter(settledBefore)) {
                    continue; // still being written, or just landed
                }
                ready.add(new Candidate(file, attributes.size(), modified));
            }
        }
        ready.sort(Comparator.comparing(Candidate::modified).thenComparing(c -> c.file().getFileName().toString()));
        int sent = 0;
        for (var candidate : ready.subList(0, Math.min(ready.size(), Math.max(1, drop.getMaxPerPoll())))) {
            var path = candidate.file();
            if (drop.getClaim() == Claim.MOVE) {
                path = claim(dir, drop, candidate.file());
                if (path == null) {
                    continue; // another pod took it
                }
            }
            try {
                engine.accept(event(name, drop, candidate, path));
            } catch (RuntimeException e) {
                if (drop.getClaim() == Claim.MOVE) {
                    // Not handed over: put it back, so the next look tries again.
                    Files.move(path, candidate.file());
                }
                throw e;
            }
            sent++;
        }
        return sent;
    }

    private static Path claim(Path dir, Drop drop, Path file) throws IOException {
        var claimedDir = Files.createDirectories(dir.resolve(drop.getClaimed()));
        var target = claimedDir.resolve(file.getFileName());
        try {
            try {
                Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(file, target);
            }
            return target;
        } catch (NoSuchFileException | FileAlreadyExistsException lost) {
            return null;
        }
    }

    private static InboundEvent event(String name, Drop drop, Candidate candidate, Path path) {
        var fileName = candidate.file().getFileName().toString();
        var data = new LinkedHashMap<String, Object>();
        data.put("drop", name);
        data.put("name", fileName);
        data.put("path", path.toAbsolutePath().toString());
        data.put("size", candidate.size());
        data.put("modifiedAt", candidate.modified().toString());
        if (drop.getLocation() != null) {
            data.put("location", drop.getLocation());
        }
        String json;
        try {
            json = JSON.writeValueAsString(data);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        var id = fileName + ":" + candidate.size() + ":" + candidate.modified().toEpochMilli();
        return new InboundEvent(drop.getDestination(), id, "file-drop://" + name, EVENT_TYPE, fileName,
                candidate.modified().toString(), fileName, "application/json", json, Map.of());
    }

    private static PathMatcher matcher(String name, Drop drop) {
        try {
            return Path.of(".").getFileSystem().getPathMatcher("glob:" + (drop.getPattern() == null ? "*" : drop.getPattern()));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("workflow.files.drops." + name + ".pattern is not a glob: " + drop.getPattern(), e);
        }
    }

    private record Candidate(Path file, long size, Instant modified) {
    }

    List<String> names() {
        return List.copyOf(drops.keySet());
    }
}
