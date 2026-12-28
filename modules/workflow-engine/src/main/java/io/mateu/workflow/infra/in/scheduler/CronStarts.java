package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.application.out.CronScheduleRepository;
import io.mateu.workflow.application.out.SchedulePauseRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.CronFileSchedule;
import io.mateu.workflow.domain.aggregates.CronSchedule;
import io.mateu.workflow.domain.aggregates.Schedule;
import io.mateu.workflow.domain.aggregates.SchedulePause;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.ScheduleCatalog;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.time.Moments;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.support.CronExpression;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Single cron scan shared by both scheduler variants (memory and JPA). For every schedule of the
 * {@link ScheduleCatalog} whose workflow is ACTIVE, publishes one {@link ProcessCreationRequested} per
 * occurrence elapsed since the last scan:
 *
 * <ul>
 *   <li>a definition's {@code cronExpression} — the legacy shorthand: no variables, read in the JVM's
 *       zone, business key {@code <defId>-cron-<local occurrence>}, exactly as before schedules existed;</li>
 *   <li>each entry {@code i} of its {@code schedules} without an id — business key
 *       {@code <defId>-cron-s<i>-<occurrence with offset>};</li>
 *   <li>each {@code cron.yaml} entry without an id targeting it — business key
 *       {@code <defId>-cron-f<hash>-<occurrence with offset>}, the hash being of the entry's cron, zone
 *       and variables, so the same entry declared in two sources still starts one process;</li>
 *   <li>each schedule with an id, wherever declared (a definition, a {@code cron.yaml}, the UI or the
 *       API) — business key {@code <defId>-cron-<id>-<occurrence with offset>}.</li>
 * </ul>
 *
 * <p>A paused schedule ({@link SchedulePause}, by id) is left out, as is the second declaration of an
 * id. The business key is derived deterministically from the schedule and the occurrence, so
 * redeliveries and concurrent pods (whose in-memory last-fire clocks differ) collapse into a single
 * process instance through the creation idempotency guard. A schedule without a zone of its own is
 * read in {@code workflow.time.zone} ({@link Moments#defaultZone()}).
 *
 * <p>Occurrences are tracked per schedule — in the database in JPA and Mongo mode, so a restart or a move
 * to another pod goes on from the occurrence fired last. One a scan sees later than the schedule's
 * {@code misfireGrace} was missed, and the schedule's {@code misfire} decides: {@code fireOnce} (default)
 * starts the latest missed one, {@code fireAll} each (at most {@link #MAX_STARTS_PER_SCAN} a scan),
 * {@code skip} none. A schedule seen for the first time starts tracking now: nothing is replayed. The
 * tracking key includes the schedule's content, so editing a schedule starts it afresh instead of replaying
 * the new expression since the old one last fired; a paused schedule is not tracked, so resuming it does not
 * replay what fell due during the pause.
 *
 * <p>With {@code overlap: skip}, an occurrence is skipped (and counts as fired) while the process the
 * schedule started last has not finished. A process asked for and not there yet — with Kafka it is created
 * asynchronously — has not finished either, for {@code workflow.flow-control.creation-grace}: after that its
 * creation is taken for lost. A scan starts one occurrence at most. In a sharded fleet every shard scans the same
 * schedules and the process may be on any of them: {@link FleetRuns} says whether it has finished, and whether
 * another shard started the occurrence this one skipped.
 */
@Slf4j
class CronStarts {

    /** The statuses of a process that has not finished, for {@code overlap: skip}. */
    static final Set<io.mateu.workflow.domain.aggregates.ProcessStatus> UNFINISHED = java.util.EnumSet.of(
            io.mateu.workflow.domain.aggregates.ProcessStatus.PENDING,
            io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING,
            io.mateu.workflow.domain.aggregates.ProcessStatus.PAUSED,
            io.mateu.workflow.domain.aggregates.ProcessStatus.ERROR);

    /** Whether the process with a business key has not finished, for {@code overlap: skip}. */
    @FunctionalInterface
    interface Running {

        boolean test(String businessKey);

        /** Whether another shard started the process with this key, which this one did not, and it has not finished. */
        default boolean onAnotherShard(String businessKey) {
            return false;
        }
    }

    /** {@link #unfinishedIn(io.mateu.workflow.application.out.ProcessRepository, State, java.time.Duration, Instant, FleetRuns)}, not sharded. */
    static Running unfinishedIn(
            io.mateu.workflow.application.out.ProcessRepository processes, State state,
            java.time.Duration creationGrace, Instant now) {
        return unfinishedIn(processes, state, creationGrace, now, null);
    }

    /**
     * Whether the process with a business key has not finished — none found: it is still to be created, until
     * {@code creationGrace} after it was asked for.
     *
     * @param fleet the other shards; null when there are none
     */
    static Running unfinishedIn(
            io.mateu.workflow.application.out.ProcessRepository processes, State state,
            java.time.Duration creationGrace, Instant now, FleetRuns fleet) {
        return new Running() {
            @Override
            public boolean test(String businessKey) {
                if (processes == null) {
                    return false;
                }
                var here = statusOf(businessKey, processes);
                if (here.isPresent()) {
                    return UNFINISHED.contains(here.get());
                }
                switch (fleet == null ? FleetRuns.Run.NOT_KNOWN : fleet.of(businessKey)) {
                    case UNFINISHED -> {
                        return true;
                    }
                    case FINISHED -> {
                        return false;
                    }
                    case UNREADABLE -> {
                        log.warn("Whether process '{}' has finished cannot be told: it is not on this shard and the"
                                + " process index cannot be read. Taken as running (overlap: skip)", businessKey);
                        return true;
                    }
                    case NOT_KNOWN -> {
                    }
                }
                var requestedAt = state.requestedAt().get(businessKey);
                var awaited = requestedAt != null && now.isBefore(requestedAt.plus(creationGrace));
                if (!awaited && fleet != null && fleet.sharded()) {
                    log.warn("Process '{}' is neither on this shard nor in the process index {} after it was asked for:"
                            + " taken as finished (overlap: skip). Without workflow.projection.enabled the index knows"
                            + " no process of another shard", businessKey, creationGrace);
                }
                return awaited;
            }

            @Override
            public boolean onAnotherShard(String businessKey) {
                if (fleet == null || !fleet.sharded()) {
                    return false;
                }
                var here = processes == null ? java.util.Optional.<io.mateu.workflow.domain.aggregates.ProcessStatus>empty()
                        : statusOf(businessKey, processes);
                if (here.isPresent()) {
                    return UNFINISHED.contains(here.get());     // another shard started it, and it was placed here
                }
                return switch (fleet.of(businessKey)) {
                    case UNFINISHED -> true;
                    case NOT_KNOWN -> fleet.askedFor(businessKey);
                    case FINISHED, UNREADABLE -> false;
                };
            }
        };
    }

    /** Of the run holding the key, also when its values cannot be opened: the other schedules go on regardless. */
    private static java.util.Optional<io.mateu.workflow.domain.aggregates.ProcessStatus> statusOf(
            String businessKey, io.mateu.workflow.application.out.ProcessRepository processes) {
        try {
            return processes.findByBusinessKey(businessKey).map(process -> process.getStatus());
        } catch (io.mateu.workflow.crypto.VariableDecryptionException e) {
            return processes.findAllByBusinessKey(businessKey).stream().filter(process -> !process.isBusinessKeyReleased())
                    .reduce((older, newer) -> newer).map(process -> process.getStatus());
        }
    }

    /** The most processes one schedule starts in one scan, catching up with {@code misfire: fireAll}. */
    static final int MAX_STARTS_PER_SCAN = 100;

    /**
     * What a scan remembers between scans, per tracking key: the occurrence fired last, and the business key
     * of the process it started last (for {@code overlap: skip}); and, per business key, when it was asked for.
     */
    record State(Map<String, ZonedDateTime> lastFireTimes, Map<String, String> lastBusinessKeys,
                 Map<String, Instant> requestedAt) {

        State(Map<String, ZonedDateTime> lastFireTimes, Map<String, String> lastBusinessKeys) {
            this(lastFireTimes, lastBusinessKeys, new java.util.HashMap<>());
        }

        static State of(Map<String, ZonedDateTime> lastFireTimes) {
            return new State(lastFireTimes, new java.util.HashMap<>());
        }
    }

    /** One scheduled start, resolved for a scan. */
    record ScheduledStart(Schedule schedule, ZoneId zone) {

        String trackingKey() {
            return schedule.trackingKey();
        }

        String definitionId() {
            return schedule.workflowId();
        }

        String businessKey(ZonedDateTime occurrence) {
            return schedule.businessKey(occurrence);
        }

        List<Variable> variables() {
            return variablesOf(schedule.schedule());
        }

        /** The next occurrence strictly after {@code after}, or empty when the expression has none. */
        Optional<ZonedDateTime> next(ZonedDateTime after) {
            return Optional.ofNullable(CronExpression.parse(schedule.schedule().cron()).next(after.withZoneSameInstant(zone)));
        }
    }

    /** A schedule's variables as the process variables each start is created with. */
    static List<Variable> variablesOf(CronSchedule schedule) {
        return schedule.variablesOrEmpty().entrySet().stream()
                .map(e -> new Variable(e.getKey(), e.getValue()))
                .toList();
    }

    static void fireDue(WorkflowDefinitionRepository workflowDefinitionRepository,
                        CronScheduleRepository cronScheduleRepository,
                        SchedulePauseRepository schedulePauseRepository,
                        Consumer<ProcessCreationRequested> sink,
                        Map<String, ZonedDateTime> lastFireTimes,
                        Instant now) {
        fireDue(workflowDefinitionRepository.findAll(),
                cronScheduleRepository == null ? List.of() : cronScheduleRepository.findAll(),
                schedulePauseRepository == null ? Set.of() : schedulePauseRepository.findAll().keySet(),
                sink, lastFireTimes, now);
    }

    static void fireDue(Collection<WorkflowDefinition> definitions,
                        Collection<CronFileSchedule> fileSchedules,
                        Consumer<ProcessCreationRequested> sink,
                        Map<String, ZonedDateTime> lastFireTimes,
                        Instant now) {
        fireDue(definitions, fileSchedules, Set.of(), sink, lastFireTimes, now);
    }

    static void fireDue(Collection<WorkflowDefinition> definitions,
                        Collection<CronFileSchedule> fileSchedules,
                        Set<String> pausedIds,
                        Consumer<ProcessCreationRequested> sink,
                        Map<String, ZonedDateTime> lastFireTimes,
                        Instant now) {
        fireDue(definitions, fileSchedules, pausedIds, sink, State.of(lastFireTimes), businessKey -> false, now);
    }

    static void fireDue(WorkflowDefinitionRepository workflowDefinitionRepository,
                        CronScheduleRepository cronScheduleRepository,
                        SchedulePauseRepository schedulePauseRepository,
                        Consumer<ProcessCreationRequested> sink,
                        State state,
                        Running running,
                        Instant now) {
        fireDue(workflowDefinitionRepository.findAll(),
                cronScheduleRepository == null ? List.of() : cronScheduleRepository.findAll(),
                schedulePauseRepository == null ? Set.of() : schedulePauseRepository.findAll().keySet(),
                sink, state, running, now);
    }

    /**
     * One scan.
     *
     * @param running whether the process with this business key has not finished — asked for a schedule with
     *                {@code overlap: skip} only
     */
    static void fireDue(Collection<WorkflowDefinition> definitions,
                        Collection<CronFileSchedule> fileSchedules,
                        Set<String> pausedIds,
                        Consumer<ProcessCreationRequested> sink,
                        State state,
                        Running running,
                        Instant now) {
        var seen = new HashSet<String>();
        for (var start : scheduledStarts(definitions, fileSchedules, pausedIds)) {
            if (!seen.add(start.trackingKey())) {
                continue;   // the same schedule twice: one start is enough
            }
            fire(start, sink, state, running, now);
        }
        // A schedule that is gone (edited, removed, paused, its definition disabled) stops being tracked.
        state.lastFireTimes().keySet().retainAll(seen);
        state.lastBusinessKeys().keySet().retainAll(seen);
        state.requestedAt().keySet().retainAll(state.lastBusinessKeys().values());
    }

    /**
     * The earliest next occurrence across the schedules {@link #fireDue} would fire — after the last
     * one fired for a tracked schedule, after {@code now} for one not tracked yet.
     */
    static Optional<Instant> nextOccurrence(WorkflowDefinitionRepository workflowDefinitionRepository,
                                            CronScheduleRepository cronScheduleRepository,
                                            SchedulePauseRepository schedulePauseRepository,
                                            Map<String, ZonedDateTime> lastFireTimes,
                                            Instant now) {
        Instant earliest = null;
        for (var start : scheduledStarts(workflowDefinitionRepository.findAll(),
                cronScheduleRepository == null ? List.of() : cronScheduleRepository.findAll(),
                schedulePauseRepository == null ? Set.of() : schedulePauseRepository.findAll().keySet())) {
            var last = lastFireTimes.getOrDefault(start.trackingKey(), now.atZone(start.zone()));
            var next = start.next(last);
            if (next.isPresent() && (earliest == null || next.get().toInstant().isBefore(earliest))) {
                earliest = next.get().toInstant();
            }
        }
        return Optional.ofNullable(earliest);
    }

    private static void fire(ScheduledStart start, Consumer<ProcessCreationRequested> sink, State state,
                             Running running, Instant now) {
        var lastFireTimes = state.lastFireTimes();
        var nowZoned = now.atZone(start.zone());
        var last = lastFireTimes.computeIfAbsent(start.trackingKey(), key -> nowZoned);
        var fired = last;
        var policy = start.schedule().schedule().misfirePolicy();
        var onTimeFrom = now.minus(start.schedule().schedule().grace());
        ZonedDateTime missed = null;    // the latest occurrence missed, for fireOnce
        int started = 0;
        var next = start.next(last);
        if (policy != CronSchedule.Misfire.FIRE_ALL && next.isPresent() && next.get().toInstant().isBefore(onTimeFrom)) {
            // Occurrences missed by more than the grace, under a policy that starts none of them or only the
            // latest: jump straight to the latest instead of stepping through each one. Stepping costs one
            // CronExpression.next() per occurrence, and an every-second schedule after a day without scans is
            // 86 400 of them (years of them after a clock jump) on the scheduler's only thread.
            var latestLate = latestBefore(start, last, onTimeFrom);
            if (policy == CronSchedule.Misfire.FIRE_ONCE) {
                missed = latestLate;
            }
            last = latestLate;
            next = start.next(last);
        }
        while (next.isPresent() && !next.get().toInstant().isAfter(now)) {
            var occurrence = next.get();
            next = start.next(occurrence);
            boolean late = occurrence.toInstant().isBefore(onTimeFrom);
            if (late && policy != CronSchedule.Misfire.FIRE_ALL) {
                if (policy == CronSchedule.Misfire.FIRE_ONCE) {
                    missed = occurrence;
                }
                last = occurrence;
                continue;
            }
            if (started >= MAX_STARTS_PER_SCAN) {
                log.warn("Schedule {} of workflow definition '{}' is catching up: {} starts this scan, the rest"
                        + " in the next", start.schedule().id(), start.definitionId(), started);
                break;
            }
            missed = null;  // an on-time occurrence makes up for the missed ones
            start(start, occurrence, last, sink, state, running, now);
            started++;
            last = occurrence;
        }
        if (missed != null) {
            log.info("Schedule {} of workflow definition '{}' missed occurrences up to {}: starting the latest once"
                    + " (misfire: fireOnce)", start.schedule().id(), start.definitionId(), missed);
            start(start, missed, fired, sink, state, running, now);
        }
        lastFireTimes.put(start.trackingKey(), last);
    }

    /**
     * The latest occurrence strictly after {@code last} and strictly before {@code bound}, given that there is
     * one ({@code start.next(last)} is before {@code bound}). Logarithmic in the gap: widens a window ending at
     * {@code bound} until it holds an occurrence, then bisects (to the second, the cron resolution) for the
     * latest point {@code t} whose next occurrence is still before {@code bound}; that occurrence is the answer.
     */
    static ZonedDateTime latestBefore(ScheduledStart start, ZonedDateTime last, Instant bound) {
        var zone = start.zone();
        long lastSecond = last.toInstant().getEpochSecond();
        long hi = bound.getEpochSecond() + (bound.getNano() > 0 ? 1 : 0);  // next(hi) is at or after bound
        long lo = lastSecond;                                              // next(lo) is before bound
        for (long width = 1; hi - width > lastSecond; width *= 2) {
            if (isBefore(start.next(Instant.ofEpochSecond(hi - width).atZone(zone)), bound)) {
                lo = hi - width;
                break;
            }
            hi = Math.max(hi - width, lastSecond + 1);
            if (width > Long.MAX_VALUE / 4) {
                break;
            }
        }
        var lowest = lo == lastSecond ? last : Instant.ofEpochSecond(lo).atZone(zone);
        while (hi - lo > 1) {
            long mid = lo + (hi - lo) / 2;
            var at = Instant.ofEpochSecond(mid).atZone(zone);
            if (isBefore(start.next(at), bound)) {
                lo = mid;
                lowest = at;
            } else {
                hi = mid;
            }
        }
        return start.next(lowest).orElseThrow();
    }

    private static boolean isBefore(Optional<ZonedDateTime> occurrence, Instant bound) {
        return occurrence.isPresent() && occurrence.get().toInstant().isBefore(bound);
    }

    /** @param last the occurrence before this one that fired, skipped or not */
    private static void start(ScheduledStart start, ZonedDateTime occurrence, ZonedDateTime last,
                              Consumer<ProcessCreationRequested> sink,
                              State state, Running running, Instant now) {
        var businessKey = start.businessKey(occurrence);
        if (start.schedule().schedule().skipsWhileRunning()) {
            var previous = state.lastBusinessKeys().get(start.trackingKey());
            // Asked for in this very scan: running, whatever the repository says of it.
            if (previous != null && (now.equals(state.requestedAt().get(previous)) || running.test(previous))) {
                log.info("Cron start for workflow definition '{}' (schedule {}, occurrence {}) skipped: process {}"
                        + " it started last has not finished (overlap: skip)",
                        start.definitionId(), start.schedule().id(), occurrence, previous);
                return;
            }
            // The last occurrence, skipped here, may have started a process from another shard, which saw the one
            // before it finished in between: that is the process to wait for, from now on.
            var skipped = start.businessKey(last);
            if (!skipped.equals(previous) && running.onAnotherShard(skipped)) {
                log.info("Cron start for workflow definition '{}' (schedule {}, occurrence {}) skipped: process {},"
                        + " which another shard started, has not finished (overlap: skip)",
                        start.definitionId(), start.schedule().id(), occurrence, skipped);
                state.lastBusinessKeys().put(start.trackingKey(), skipped);
                state.requestedAt().put(skipped, now);
                return;
            }
        }
        log.info("Cron start for workflow definition '{}' (schedule {}, occurrence {}, key {})",
                start.definitionId(), start.schedule().id(), occurrence, businessKey);
        // The scheduler is the engine acting for itself, not a caller: SYSTEM says so, so a
        // definition with flow-authorization requirements still runs on its schedule.
        sink.accept(new ProcessCreationRequested(start.definitionId(), businessKey, start.variables(),
                null, AuthorizationContext.SYSTEM));
        state.lastBusinessKeys().put(start.trackingKey(), businessKey);
        state.requestedAt().put(businessKey, now);
    }

    static List<ScheduledStart> scheduledStarts(Collection<WorkflowDefinition> definitions,
                                                Collection<CronFileSchedule> fileSchedules) {
        return scheduledStarts(definitions, fileSchedules, Set.of());
    }

    /**
     * Every scheduled start that should fire: its workflow ACTIVE, not paused, the owning declaration
     * of its id. Invalid ones (unparseable cron, unknown zone) are logged and left out — a definition
     * loaded without validation (memory mode) cannot break the scan.
     */
    static List<ScheduledStart> scheduledStarts(Collection<WorkflowDefinition> definitions,
                                                Collection<CronFileSchedule> fileSchedules,
                                                Set<String> pausedIds) {
        var active = new HashSet<String>();
        for (var definition : definitions) {
            if (definition.id() != null && definition.status().accceptsNewInstances()) {
                active.add(definition.id());
            }
        }
        var starts = new ArrayList<ScheduledStart>();
        for (var schedule : ScheduleCatalog.of(definitions, fileSchedules)) {
            if (schedule.duplicateOf() != null || !active.contains(schedule.workflowId())
                    || pausedIds.contains(schedule.id())) {
                continue;   // a second declaration; unknown, disabled or archived workflow; paused
            }
            resolve(schedule).ifPresent(starts::add);
        }
        return starts;
    }

    private static Optional<ScheduledStart> resolve(Schedule schedule) {
        var cron = schedule.schedule().cron();
        if (cron == null || !CronExpression.isValidExpression(cron)) {
            log.error("Invalid cron expression '{}' ({}) on workflow definition '{}', skipping",
                    cron, schedule.declaredIn(), schedule.workflowId());
            return Optional.empty();
        }
        var zone = schedule.effectiveZone();
        if (zone.isEmpty()) {
            log.error("Invalid zone '{}' ({}) on workflow definition '{}', skipping",
                    schedule.schedule().zone(), schedule.declaredIn(), schedule.workflowId());
            return Optional.empty();
        }
        return Optional.of(new ScheduledStart(schedule, zone.get()));
    }

    /** First 8 hex chars of a SHA-256 over the schedule's cron, zone and variables (in name order). */
    static String contentHash(CronSchedule schedule) {
        return Schedule.contentHash(schedule);
    }

    private CronStarts() {
    }
}
