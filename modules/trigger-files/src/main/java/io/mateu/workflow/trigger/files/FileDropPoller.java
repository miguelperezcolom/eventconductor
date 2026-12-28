package io.mateu.workflow.trigger.files;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.trigger.files.FileDropProperties.Claim;
import io.mateu.workflow.trigger.files.FileDropProperties.Drop;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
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
import java.util.function.Function;

/**
 * Looks at each drop when it is due and hands every settled file to the engine as an
 * {@code eventconductor.file.arrived} event. A {@link SchedulerPass}, so the {@code workflow-test} kit
 * drives it with its clock like any engine job.
 *
 * <p>Exactly-once per file comes from the engine's receipts: the event's source is
 * {@code file-drop://<drop>} and its id {@code <name>:<size>:<modified millis>}, so the same file seen
 * on the next look is a duplicate, and a file replaced by a new one of the same name is new.
 *
 * <p><b>Whose turn it is.</b> {@code maxPerPoll} counts the files the engine has not taken yet. The ones it took
 * and that stay in the drop are handed over again too (a trigger added or resumed since may want them), but apart,
 * at most as many per look, so they never keep a new file waiting. A file nobody took goes behind the ones not tried
 * yet, and one the engine refuses waits longer each time, up to {@link #MAX_REFUSED_WAIT}. All of it is remembered
 * only for the files that are in the drop; a node that starts afresh learns it from the receipts.
 *
 * <p><b>{@code claim: move}.</b> A file keeps its name in {@code claimed/} unless one of that name is still there:
 * {@code data.name} is always the name it has now, and {@code data.originalName} the one it arrived with.
 * While it is moved and handed over, a hidden {@code .claim} file beside it says so ({@link Claims}): when a node dies
 * in between, any node hands the file over again, and the receipts tell whether its process had started.
 */
public class FileDropPoller implements SchedulerPass, AutoCloseable {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(FileDropPoller.class);

    public static final String EVENT_TYPE = "eventconductor.file.arrived";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long TICK_MILLIS = 1000;

    private final Map<String, Drop> drops;
    /** The longest a file the engine refuses waits to be handed over again. */
    static final Duration MAX_REFUSED_WAIT = Duration.ofMinutes(10);

    private final Function<InboundEvent, InboundEventService.Result> engine;
    /** By drop, what became of each file that is in it now, by its event's id. */
    private final Map<String, Map<String, Attempt>> attempts = new ConcurrentHashMap<>();
    private final Map<String, Instant> nextDue = new ConcurrentHashMap<>();
    private ScheduledExecutorService loop;
    private boolean startWhenReady;

    public FileDropPoller(Map<String, Drop> drops, Function<InboundEvent, InboundEventService.Result> engine) {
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

    /**
     * Has the loop start once the application is ready, its definitions imported (from Git too): a file handed over
     * before that finds no trigger, and with {@code claim: move} is not looked at again.
     */
    void startWhenReady() {
        startWhenReady = true;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void applicationReady() {
        if (startWhenReady) {
            start();
        }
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
                ready.add(new Candidate(file, fileName, attributes.size(), modified, null));
            }
        }
        var claims = drop.getClaim() == Claim.MOVE ? new Claims(dir.resolve(drop.getClaimed())) : null;
        if (claims != null) {
            // Claimed by a node that did not get to hand them over.
            claims.abandoned(dir, EngineClock.instant()).forEach(claim -> ready.add(new Candidate(null, claim.name(),
                    claim.size(), claim.modified(), claim)));
        }
        var tried = attempts.computeIfAbsent(name, n -> new ConcurrentHashMap<>());
        tried.keySet().retainAll(ready.stream().map(Candidate::id).collect(java.util.stream.Collectors.toSet()));
        ready.sort(Comparator.comparing((Candidate c) -> lastTry(tried, c)).thenComparing(Candidate::modified)
                .thenComparing(Candidate::name));
        var max = Math.max(1, drop.getMaxPerPoll());
        var now = EngineClock.instant();
        int sent = 0;
        int fresh = 0;
        int again = 0;
        for (var candidate : ready) {
            var before = tried.get(candidate.id());
            var taken = before != null && before.taken();
            if ((taken ? again : fresh) >= max || (before != null && now.isBefore(before.notBefore()))) {
                continue;
            }
            // Written first: a file whose hand-over fails goes behind the ones not tried yet.
            tried.put(candidate.id(), new Attempt(now, taken, before == null ? 0 : before.refusals(), Instant.MIN));
            var claim = candidate.claim();
            if (claims != null && claim == null) {
                claim = claims.claim(candidate.file(), candidate.name(), candidate.size(), candidate.modified());
                if (claim == null) {
                    continue; // another pod took it
                }
            }
            InboundEventService.Result result;
            try {
                result = handOver(name, event(name, drop, candidate, claim == null ? candidate.file() : claim.file()));
            } catch (RuntimeException e) {
                if (claim != null) {
                    claims.giveBack(claim, dir); // not handed over: the next look tries again
                }
                throw e;
            }
            sent++;
            var refused = result == null || result.refused();
            var used = !refused && result.taken();
            if (claim != null) {
                if (refused || (result.held() && !used)) {
                    claims.giveBack(claim, dir);
                } else {
                    claims.done(claim);
                }
            }
            if (refused) {
                var refusals = (before == null ? 0 : before.refusals()) + 1;
                tried.put(candidate.id(), new Attempt(now, false, refusals, now.plus(refusedWait(drop, refusals))));
            } else {
                tried.put(candidate.id(), new Attempt(now, used, 0, Instant.MIN));
            }
            if (taken) {
                again++;
            } else if (!used || result.duplicates().isEmpty()) {
                fresh++; // a duplicate the first time it is seen here: another node's, or from before a restart
            }
        }
        return sent;
    }

    /** What the engine did with the event; null when what it starts does not fit where it has to be sent. */
    private InboundEventService.Result handOver(String name, InboundEvent event) {
        try {
            return engine.apply(event);
        } catch (RuntimeException e) {
            if (!io.mateu.workflow.kafka.PermanentSendFailures.isPermanent(e)) {
                throw e;
            }
            log.warn("File drop '{}': {} cannot be handed over as it is: {}", name, event.subject(), e.getMessage());
            return null;
        }
    }

    private static Instant lastTry(Map<String, Attempt> tried, Candidate candidate) {
        var attempt = tried.get(candidate.id());
        return attempt == null ? Instant.MIN : attempt.at();
    }

    /** {@code every}, twice that, four times… up to {@link #MAX_REFUSED_WAIT}. */
    private static Duration refusedWait(Drop drop, int refusals) {
        var wait = drop.getEvery().multipliedBy(1L << Math.min(20, refusals - 1));
        return wait.compareTo(MAX_REFUSED_WAIT) < 0 ? wait : MAX_REFUSED_WAIT;
    }

    private static InboundEvent event(String name, Drop drop, Candidate candidate, Path path) {
        var fileName = candidate.name();
        var data = new LinkedHashMap<String, Object>();
        data.put("drop", name);
        data.put("name", path.getFileName().toString());
        data.put("originalName", fileName);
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
        return new InboundEvent(drop.getDestination(), candidate.id(), "file-drop://" + name, EVENT_TYPE, fileName,
                candidate.modified().toString(), fileName, "application/json", json, Map.of());
    }

    private static PathMatcher matcher(String name, Drop drop) {
        try {
            return Path.of(".").getFileSystem().getPathMatcher("glob:" + (drop.getPattern() == null ? "*" : drop.getPattern()));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("workflow.files.drops." + name + ".pattern is not a glob: " + drop.getPattern(), e);
        }
    }

    /** A file to hand over: one in the drop, or one already claimed ({@code claim}, and then no {@code file}). */
    private record Candidate(Path file, String name, long size, Instant modified, Claims.Claim claim) {

        String id() {
            return name + ":" + size + ":" + modified.toEpochMilli();
        }
    }

    /** What became of a file: when it was last handed over, whether the engine took it, and how long to leave it. */
    private record Attempt(Instant at, boolean taken, int refusals, Instant notBefore) {
    }

    List<String> names() {
        return List.copyOf(drops.keySet());
    }
}
