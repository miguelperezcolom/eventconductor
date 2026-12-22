package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One scheduled start: at every occurrence of {@code cron}, read in {@code zone}, the engine creates
 * a process instance whose initial variables are {@code variables}.
 *
 * <p>Carried in a definition's {@code schedules} list, and — with the workflow it targets — in a
 * {@code cron.yaml} file next to the definitions (see {@code CronFileSchedule}).
 *
 * @param id        the schedule's name, optional ({@code nightly-report}): one schedule per id across
 *                  the engine. It is what a pause is kept under, and what a schedule created from the
 *                  UI or the API is matched by when the same id later arrives in a file — the file's
 *                  entry then replaces it. Null means none: the engine derives one (see
 *                  {@code Schedule}).
 * @param cron      a Spring cron expression: six fields, seconds first ({@code "0 0 9 * * MON-FRI"})
 * @param zone      the IANA zone the expression is read in; null means the engine's
 *                  {@code workflow.time.zone} (the JVM's zone unless configured)
 * @param variables the process variables each start is created with, by name; null or empty means none
 * @param misfire   what to do with occurrences no node started on time (the engine was down, restarting or
 *                  moving): {@code fireOnce} (default) starts the latest of them, once; {@code fireAll} starts
 *                  each; {@code skip} starts none. An occurrence is missed when it is older than
 *                  {@code misfireGrace} by the time a scan sees it
 * @param misfireGrace how late an occurrence may still start as if on time, an ISO-8601 duration; null means
 *                  one minute
 * @param overlap   {@code allow} (default): every occurrence starts a process; {@code skip}: an occurrence is
 *                  skipped while the process the schedule started last has not finished
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@com.fasterxml.jackson.annotation.JsonPropertyOrder({"id", "cron", "zone", "variables", "misfire", "misfireGrace",
        "overlap"})
public record CronSchedule(String id, String cron, String zone, Map<String, String> variables,
                           String misfire, String misfireGrace, String overlap) {

    /** How a schedule treats the occurrences no node started on time. */
    public enum Misfire { FIRE_ONCE, FIRE_ALL, SKIP }

    /** The grace when a schedule declares none. */
    public static final java.time.Duration DEFAULT_MISFIRE_GRACE = java.time.Duration.ofMinutes(1);

    public CronSchedule {
        id = id == null || id.isBlank() ? null : id.trim();
        cron = cron == null ? null : cron.trim();
        zone = zone == null || zone.isBlank() ? null : zone.trim();
        misfire = misfire == null || misfire.isBlank() ? null : misfire.trim();
        misfireGrace = misfireGrace == null || misfireGrace.isBlank() ? null : misfireGrace.trim();
        overlap = overlap == null || overlap.isBlank() ? null : overlap.trim();
        // Insertion order kept: it is the order the author wrote the variables in, and the order the
        // detail view lists them in. Null stays null so the exporter does not write `variables: {}`.
        variables = variables == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(variables));
    }

    /** A schedule with the default catch-up and overlap: the shape before they existed. */
    public CronSchedule(String id, String cron, String zone, Map<String, String> variables) {
        this(id, cron, zone, variables, null, null, null);
    }

    /** A schedule without an id of its own. */
    public CronSchedule(String cron, String zone, Map<String, String> variables) {
        this(null, cron, zone, variables);
    }

    /** A schedule with no id, no zone of its own and no variables. */
    public CronSchedule(String cron) {
        this(null, cron, null, null);
    }

    /** The same schedule under another id (null for none). */
    public CronSchedule withId(String newId) {
        return new CronSchedule(newId, cron, zone, variables, misfire, misfireGrace, overlap);
    }

    /**
     * The first occurrence after {@code now}, in the schedule's zone ({@code workflow.time.zone} when it
     * names none); empty when the expression never fires again or the schedule is invalid. For display:
     * the scheduler computes its own occurrences from when it last fired.
     */
    public java.util.Optional<java.time.ZonedDateTime> nextFire(java.time.Instant now) {
        try {
            var zoneId = zone == null ? io.mateu.workflow.time.Moments.defaultZone() : java.time.ZoneId.of(zone);
            return java.util.Optional.ofNullable(
                    org.springframework.scheduling.support.CronExpression.parse(cron).next(now.atZone(zoneId)));
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
    }

    /** The same schedule with these catch-up and overlap settings (null for the defaults). */
    public CronSchedule withPolicies(String newMisfire, String newMisfireGrace, String newOverlap) {
        return new CronSchedule(id, cron, zone, variables, newMisfire, newMisfireGrace, newOverlap);
    }

    /** {@link #misfire()} as a policy; {@code FIRE_ONCE} when absent or unknown. */
    public Misfire misfirePolicy() {
        if ("fireAll".equals(misfire)) {
            return Misfire.FIRE_ALL;
        }
        return "skip".equals(misfire) ? Misfire.SKIP : Misfire.FIRE_ONCE;
    }

    /** {@link #misfireGrace()} as a duration; {@link #DEFAULT_MISFIRE_GRACE} when absent or invalid. */
    public java.time.Duration grace() {
        try {
            var parsed = misfireGrace == null ? null : java.time.Duration.parse(misfireGrace);
            return parsed == null || parsed.isNegative() || parsed.isZero() ? DEFAULT_MISFIRE_GRACE : parsed;
        } catch (RuntimeException e) {
            return DEFAULT_MISFIRE_GRACE;
        }
    }

    /** Whether an occurrence is skipped while the schedule's last process has not finished. */
    public boolean skipsWhileRunning() {
        return "skip".equals(overlap);
    }

    /** The variables, never null. */
    public Map<String, String> variablesOrEmpty() {
        return variables == null ? Map.of() : variables;
    }
}
