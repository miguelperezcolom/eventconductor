package io.mateu.workflow.infra.in.scheduler;

import org.junit.jupiter.api.parallel.Isolated;

import io.mateu.workflow.domain.aggregates.CronFileSchedule;
import io.mateu.workflow.domain.aggregates.CronSchedule;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.aggregates.WorkflowStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.time.Moments;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
// Changes JVM-wide state (the engine clock, system properties or logging), so it runs with no other test class.
@Isolated
class CronStartsTest {

    private final List<ProcessCreationRequested> fired = new ArrayList<>();
    private final Map<String, ZonedDateTime> lastFireTimes = new HashMap<>();

    @AfterEach
    void resetDefaultZone() {
        Moments.setDefaultZone(null);
    }

    private static WorkflowDefinition definition(String id, String cronExpression, List<CronSchedule> schedules) {
        return new WorkflowDefinition(id, id, 1, null, false, 0, false, cronExpression, 0,
                List.of())
                .withSchedules(schedules);
    }

    private void scan(List<WorkflowDefinition> definitions, List<CronFileSchedule> fileSchedules, String instant) {
        CronStarts.fireDue(definitions, fileSchedules, fired::add, lastFireTimes, Instant.parse(instant));
    }

    private static Map<String, String> vars(String... nameValues) {
        var map = new LinkedHashMap<String, String>();
        for (int i = 0; i < nameValues.length; i += 2) {
            map.put(nameValues[i], nameValues[i + 1]);
        }
        return map;
    }

    @Test
    void firstScanOnlyStartsTheClockSoMissedOccurrencesAreNotReplayed() {
        var defs = List.of(definition("daily", null, List.of(new CronSchedule("0 0 9 * * *", "UTC", null))));

        scan(defs, List.of(), "2026-10-14T12:00:00Z");

        assertThat(fired).isEmpty();
    }

    @Test
    void aScheduleStartsAProcessWithItsVariablesAndADistinctDeterministicKey() {
        var defs = List.of(definition("report", null, List.of(
                new CronSchedule("0 0 9 * * *", "Europe/Madrid", vars("region", "EMEA", "format", "pdf")),
                new CronSchedule("0 0 9 * * *", "America/New_York", vars("region", "AMER")))));

        scan(defs, List.of(), "2026-10-14T06:00:00Z");
        scan(defs, List.of(), "2026-10-14T07:00:01Z");   // 09:00 Madrid (UTC+2)

        assertThat(fired).hasSize(1);
        var start = fired.get(0);
        assertThat(start.workflowDefinitionId()).isEqualTo("report");
        assertThat(start.businessKey()).isEqualTo("report-cron-s0-2026-10-14T09:00:00+02:00");
        assertThat(start.variables()).containsExactly(new Variable("region", "EMEA"), new Variable("format", "pdf"));
        assertThat(start.caller()).isEqualTo(AuthorizationContext.SYSTEM);

        scan(defs, List.of(), "2026-10-14T13:00:01Z");   // 09:00 New York (UTC-4)

        assertThat(fired).hasSize(2);
        assertThat(fired.get(1).businessKey()).isEqualTo("report-cron-s1-2026-10-14T09:00:00-04:00");
        assertThat(fired.get(1).variables()).containsExactly(new Variable("region", "AMER"));
    }

    @Test
    void theLegacyCronExpressionKeepsItsKeyAndStartsWithoutVariables() {
        var zone = ZoneId.systemDefault();
        var t0 = LocalDateTime.of(2026, 10, 14, 10, 0, 0).atZone(zone).toInstant();
        var defs = List.of(definition("nightly", "0 30 10 * * *", List.of(new CronSchedule("0 30 10 * * *", "UTC", null))));

        CronStarts.fireDue(defs, List.of(), fired::add, lastFireTimes, t0);
        CronStarts.fireDue(defs, List.of(), fired::add, lastFireTimes, t0.plusSeconds(31 * 60));

        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .contains("nightly-cron-2026-10-14T10:30:00");
        var legacy = fired.stream().filter(f -> f.businessKey().equals("nightly-cron-2026-10-14T10:30:00")).findFirst().orElseThrow();
        assertThat(legacy.variables()).isEmpty();
    }

    /**
     * The legacy key is the occurrence's local time, and a zone that puts its clocks back runs one
     * local hour twice: the second pass had the keys of the first, so its starts collapsed into the
     * processes of an hour before. Europe/Madrid, 2027-10-31: 03:00 CEST becomes 02:00 CET at 01:00Z.
     */
    @Test
    void theLegacyCronExpressionStartsEveryOccurrenceOfTheHourTheClocksRepeat() {
        var before = java.util.TimeZone.getDefault();
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/Madrid"));
        try {
            var defs = List.of(definition("poll", "0 */30 * * * *", null));
            for (var t = Instant.parse("2027-10-30T23:29:00Z"); t.isBefore(Instant.parse("2027-10-31T02:01:00Z"));
                 t = t.plusSeconds(60)) {
                CronStarts.fireDue(defs, List.of(), fired::add, lastFireTimes, t);
            }
        } finally {
            java.util.TimeZone.setDefault(before);
        }

        assertThat(fired).extracting(ProcessCreationRequested::businessKey).containsExactly(
                // An unambiguous time keeps the key it always had — and so does the first pass.
                "poll-cron-2027-10-31T01:30:00",
                "poll-cron-2027-10-31T02:00:00",
                "poll-cron-2027-10-31T02:30:00",
                // The second pass says which one it is.
                "poll-cron-2027-10-31T02:00:00+01:00",
                "poll-cron-2027-10-31T02:30:00+01:00",
                "poll-cron-2027-10-31T03:00:00");
    }

    @Test
    void eachScheduleIsTrackedOnItsOwnSoBothFireEveryOccurrence() {
        var defs = List.of(definition("multi", null, List.of(
                new CronSchedule("0 * * * * *", "UTC", null),
                new CronSchedule("30 * * * * *", "UTC", null))));

        scan(defs, List.of(), "2026-10-14T12:00:01Z");
        scan(defs, List.of(), "2026-10-14T12:01:01Z");
        scan(defs, List.of(), "2026-10-14T12:02:01Z");

        assertThat(fired).extracting(ProcessCreationRequested::businessKey).containsExactlyInAnyOrder(
                "multi-cron-s0-2026-10-14T12:01:00Z", "multi-cron-s0-2026-10-14T12:02:00Z",
                "multi-cron-s1-2026-10-14T12:00:30Z", "multi-cron-s1-2026-10-14T12:01:30Z");
    }

    @Test
    void aScheduleWithoutAZoneIsReadInTheEngineZone() {
        Moments.setDefaultZone(ZoneId.of("Asia/Tokyo"));
        var defs = List.of(definition("tokyo", null, List.of(new CronSchedule("0 0 9 * * *"))));

        scan(defs, List.of(), "2026-10-13T23:00:00Z");
        scan(defs, List.of(), "2026-10-14T00:00:01Z");   // 09:00 in Tokyo (UTC+9)

        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .containsExactly("tokyo-cron-s0-2026-10-14T09:00:00+09:00");
    }

    @Test
    void cronFileEntriesStartTheirWorkflowWithAContentKeyAndOnlyOnceWhenDeclaredTwice() {
        var defs = List.of(definition("billing", null, null));
        var schedule = new CronSchedule("0 0 * * * *", "UTC", vars("cycle", "hourly"));
        var files = List.of(
                new CronFileSchedule("classpath:/workflows/cron.yaml", 0, "billing", schedule),
                new CronFileSchedule("/srv/defs", 0, "billing", schedule),
                new CronFileSchedule("/srv/defs", 1, "missing", new CronSchedule("0 0 * * * *", "UTC", null)));

        scan(defs, files, "2026-10-14T11:59:00Z");
        scan(defs, files, "2026-10-14T12:00:01Z");

        var hash = CronStarts.contentHash(schedule);
        assertThat(hash).hasSize(8);
        assertThat(fired).hasSize(1);
        assertThat(fired.get(0).businessKey()).isEqualTo("billing-cron-f" + hash + "-2026-10-14T12:00:00Z");
        assertThat(fired.get(0).variables()).containsExactly(new Variable("cycle", "hourly"));
    }

    @Test
    void disabledDefinitionsDoNotStartEvenFromCronFiles() {
        var disabled = definition("off", "0 * * * * *", List.of(new CronSchedule("0 * * * * *", "UTC", null)))
                .withRuntimeStatus(WorkflowStatus.DISABLED);
        var files = List.of(new CronFileSchedule("src", 0, "off", new CronSchedule("0 * * * * *", "UTC", null)));

        scan(List.of(disabled), files, "2026-10-14T12:00:01Z");
        scan(List.of(disabled), files, "2026-10-14T12:05:01Z");

        assertThat(fired).isEmpty();
        assertThat(lastFireTimes).isEmpty();
    }

    @Test
    void anInvalidScheduleIsSkippedWithoutStoppingTheOthers() {
        var defs = List.of(definition("mixed", "not a cron", List.of(
                new CronSchedule("0 * * * * *", "Mars/Olympus", null),
                new CronSchedule("0 * * * * *", "UTC", null))));

        scan(defs, List.of(), "2026-10-14T12:00:01Z");
        scan(defs, List.of(), "2026-10-14T12:01:01Z");

        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .containsExactly("mixed-cron-s1-2026-10-14T12:01:00Z");
    }

    @Test
    void anEditedOrRemovedScheduleStopsBeingTrackedAndDoesNotReplay() {
        var hourly = List.of(definition("edit", null, List.of(new CronSchedule("0 0 * * * *", "UTC", null))));
        scan(hourly, List.of(), "2026-10-14T10:00:01Z");
        assertThat(lastFireTimes).hasSize(1);

        // Same index, new expression: a fresh clock, not "every minute since the hourly one last fired".
        var everyMinute = List.of(definition("edit", null, List.of(new CronSchedule("0 * * * * *", "UTC", null))));
        scan(everyMinute, List.of(), "2026-10-14T10:30:01Z");
        assertThat(fired).isEmpty();
        assertThat(lastFireTimes).hasSize(1);

        scan(List.of(definition("edit", null, null)), List.of(), "2026-10-14T10:31:01Z");
        assertThat(fired).isEmpty();
        assertThat(lastFireTimes).isEmpty();
    }

    @Test
    void nextFireIsComputedInTheScheduleZone() {
        var next = new CronSchedule("0 0 9 * * *", "Europe/Madrid", null).nextFire(Instant.parse("2026-10-14T08:00:00Z"));
        assertThat(next).hasValueSatisfying(n -> assertThat(n.toInstant()).isEqualTo(Instant.parse("2026-10-15T07:00:00Z")));
        assertThat(new CronSchedule("bad").nextFire(Instant.now())).isEmpty();
    }

    @Test
    void aPausedScheduleDoesNotFireAndResumingDoesNotReplayWhatFellDueMeanwhile() {
        var defs = List.of(definition("report", null, List.of(new CronSchedule("hourly", "0 0 * * * *", "UTC", null))));

        CronStarts.fireDue(defs, List.of(), java.util.Set.of(), fired::add, lastFireTimes, Instant.parse("2026-10-14T10:30:00Z"));
        CronStarts.fireDue(defs, List.of(), java.util.Set.of("hourly"), fired::add, lastFireTimes, Instant.parse("2026-10-14T11:00:01Z"));
        CronStarts.fireDue(defs, List.of(), java.util.Set.of("hourly"), fired::add, lastFireTimes, Instant.parse("2026-10-14T12:00:01Z"));
        assertThat(fired).isEmpty();

        CronStarts.fireDue(defs, List.of(), java.util.Set.of(), fired::add, lastFireTimes, Instant.parse("2026-10-14T12:30:00Z"));
        CronStarts.fireDue(defs, List.of(), java.util.Set.of(), fired::add, lastFireTimes, Instant.parse("2026-10-14T13:00:01Z"));
        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .containsExactly("report-cron-hourly-2026-10-14T13:00:00Z");
    }

    @Test
    void aScheduleHandedOverFromTheUiToGitNeitherRepeatsNorSkipsAnOccurrence() {
        var defs = List.of(definition("report", null, null));
        var schedule = new CronSchedule("nightly", "0 0 * * * *", "UTC", vars("region", "EMEA"));
        var fromUi = List.of(new CronFileSchedule(io.mateu.workflow.domain.aggregates.Schedule.API_SOURCE, 0, "report", schedule));
        var fromGit = List.of(new CronFileSchedule("https://git.example.com/defs.git", 0, "report", schedule));
        // Both at once — the instant between the file's import and the UI copy's deletion.
        var both = new ArrayList<CronFileSchedule>(fromUi);
        both.addAll(fromGit);

        scan(defs, fromUi, "2026-10-14T10:30:00Z");
        scan(defs, fromUi, "2026-10-14T11:00:01Z");
        scan(defs, both, "2026-10-14T11:30:00Z");
        scan(defs, fromGit, "2026-10-14T12:00:01Z");

        assertThat(fired).extracting(ProcessCreationRequested::businessKey).containsExactly(
                "report-cron-nightly-2026-10-14T11:00:00Z", "report-cron-nightly-2026-10-14T12:00:00Z");
    }

    // --- Catch-up (misfire) and overlap ---

    private final Map<String, String> lastBusinessKeys = new HashMap<>();
    private final java.util.Set<String> running = new java.util.HashSet<>();

    private void scanWithState(List<WorkflowDefinition> definitions, String instant) {
        CronStarts.fireDue(definitions, List.of(), java.util.Set.of(), fired::add,
                new CronStarts.State(lastFireTimes, lastBusinessKeys), running::contains, Instant.parse(instant));
    }

    private static List<WorkflowDefinition> hourly(String misfire, String grace, String overlap) {
        return List.of(definition("hourly", null, List.of(
                new CronSchedule("hourly", "0 0 * * * *", "UTC", null, misfire, grace, overlap))));
    }

    @Test
    void missedOccurrencesStartTheLatestOnceByDefault() {
        var defs = hourly(null, null, null);
        scanWithState(defs, "2026-10-14T08:30:00Z");      // tracked from here
        scanWithState(defs, "2026-10-14T12:30:00Z");      // down 09:00..12:00

        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .containsExactly("hourly-cron-hourly-2026-10-14T12:00:00Z");
        scanWithState(defs, "2026-10-14T13:00:05Z");      // and on time from then on
        assertThat(fired).hasSize(2);
    }

    @Test
    void anOccurrenceWithinTheGraceIsOnTimeAndMakesUpForTheMissedOnes() {
        var defs = hourly(null, "PT10M", null);
        scanWithState(defs, "2026-10-14T08:30:00Z");
        scanWithState(defs, "2026-10-14T12:05:00Z");      // 12:00 is 5 minutes late: on time

        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .containsExactly("hourly-cron-hourly-2026-10-14T12:00:00Z");
    }

    @Test
    void fireAllStartsEachMissedOccurrence() {
        var defs = hourly("fireAll", null, null);
        scanWithState(defs, "2026-10-14T08:30:00Z");
        scanWithState(defs, "2026-10-14T12:30:00Z");

        assertThat(fired).extracting(ProcessCreationRequested::businessKey).containsExactly(
                "hourly-cron-hourly-2026-10-14T09:00:00Z", "hourly-cron-hourly-2026-10-14T10:00:00Z",
                "hourly-cron-hourly-2026-10-14T11:00:00Z", "hourly-cron-hourly-2026-10-14T12:00:00Z");
    }

    @Test
    void fireAllCatchesUpAHundredAScan() {
        var defs = List.of(definition("often", null, List.of(
                new CronSchedule("often", "0 * * * * *", "UTC", null, "fireAll", null, null))));
        scanWithState(defs, "2026-10-14T00:00:30Z");
        scanWithState(defs, "2026-10-14T04:00:30Z");      // 240 minutes missed

        assertThat(fired).hasSize(CronStarts.MAX_STARTS_PER_SCAN);
        scanWithState(defs, "2026-10-14T04:00:30Z");
        scanWithState(defs, "2026-10-14T04:00:30Z");
        assertThat(fired).hasSize(240);
        assertThat(fired.get(239).businessKey()).isEqualTo("often-cron-often-2026-10-14T04:00:00Z");
    }

    @Test
    void skipStartsNoneOfTheMissedOccurrences() {
        var defs = hourly("skip", null, null);
        scanWithState(defs, "2026-10-14T08:30:00Z");
        scanWithState(defs, "2026-10-14T12:30:00Z");

        assertThat(fired).isEmpty();
        scanWithState(defs, "2026-10-14T13:00:05Z");
        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .containsExactly("hourly-cron-hourly-2026-10-14T13:00:00Z");
    }

    @Test
    void overlapSkipLeavesOutAnOccurrenceWhileTheLastRunHasNotFinished() {
        var defs = hourly(null, null, "skip");
        scanWithState(defs, "2026-10-14T08:30:00Z");
        scanWithState(defs, "2026-10-14T09:00:05Z");
        assertThat(fired).hasSize(1);
        running.add("hourly-cron-hourly-2026-10-14T09:00:00Z");

        scanWithState(defs, "2026-10-14T10:00:05Z");      // the 09:00 run is still going
        assertThat(fired).hasSize(1);

        running.clear();
        scanWithState(defs, "2026-10-14T11:00:05Z");
        assertThat(fired).extracting(ProcessCreationRequested::businessKey).containsExactly(
                "hourly-cron-hourly-2026-10-14T09:00:00Z", "hourly-cron-hourly-2026-10-14T11:00:00Z");
    }

    @Test
    void overlapAllowStartsEveryOccurrenceWhateverIsRunning() {
        var defs = hourly(null, null, null);
        scanWithState(defs, "2026-10-14T08:30:00Z");
        scanWithState(defs, "2026-10-14T09:00:05Z");
        running.add("hourly-cron-hourly-2026-10-14T09:00:00Z");
        scanWithState(defs, "2026-10-14T10:00:05Z");

        assertThat(fired).hasSize(2);
    }

    /** The latest occurrence after {@code last} and before {@code bound}, one occurrence at a time. */
    private static ZonedDateTime latestByStepping(CronStarts.ScheduledStart start, ZonedDateTime last, Instant bound) {
        ZonedDateTime latest = null;
        for (var next = start.next(last); next.isPresent() && next.get().toInstant().isBefore(bound);
             next = start.next(next.get())) {
            latest = next.get();
        }
        return latest;
    }

    @Test
    void jumpingToTheLatestMissedOccurrenceFindsTheOneSteppingWould() {
        var expressions = List.of("* * * * * *", "*/7 * * * * *", "0 * * * * *", "30 15 * * * *", "0 0 9 * * MON-FRI",
                "0 0 2 * * *", "0 30 1 * * SUN", "*/10 * 9-17 * * MON-FRI");
        var zones = List.of("UTC", "Europe/Madrid", "America/New_York", "Asia/Kolkata");
        var lasts = List.of("2026-03-28T23:59:59Z", "2026-10-24T22:00:00.250Z", "2027-01-01T00:00:00Z");
        var gaps = List.of(java.time.Duration.ofSeconds(3), java.time.Duration.ofMinutes(5), java.time.Duration.ofHours(7),
                java.time.Duration.ofDays(2));
        int compared = 0;
        for (var cron : expressions) {
            for (var zone : zones) {
                var start = CronStarts.scheduledStarts(List.of(definition("j", null,
                        List.of(new CronSchedule(cron, zone, null)))), List.of()).get(0);
                for (var lastText : lasts) {
                    var last = Instant.parse(lastText).atZone(ZoneId.of(zone));
                    for (var gap : gaps) {
                        var bound = last.toInstant().plus(gap);
                        var expected = latestByStepping(start, last, bound);
                        if (expected == null) {
                            continue;   // nothing missed in that gap: the jump is not taken
                        }
                        assertThat(CronStarts.latestBefore(start, last, bound))
                                .as("%s in %s, from %s, %s later", cron, zone, lastText, gap)
                                .isEqualTo(expected);
                        compared++;
                    }
                }
            }
        }
        assertThat(compared).isGreaterThan(200);
    }

    @Test
    void yearsWithoutAScanStartTheLatestOccurrenceOnceAndQuickly() {
        // An every-second schedule after a five-year gap (a node down, or the engine clock moved): stepping through
        // its 158 million occurrences kept the scheduler's only thread busy for minutes.
        var defs = List.of(definition("busy", null, List.of(new CronSchedule("* * * * * *", "UTC", null))));
        scan(defs, List.of(), "2026-12-22T21:00:00Z");

        var began = System.nanoTime();
        scan(defs, List.of(), "2031-12-22T21:00:00Z");

        assertThat(java.time.Duration.ofNanos(System.nanoTime() - began)).isLessThan(java.time.Duration.ofSeconds(2));
        // fireOnce: the on-time occurrences of the last minute (the grace) make up for the missed ones, as before
        assertThat(fired).hasSize(61);
        assertThat(fired.get(0).businessKey()).contains("2031-12-22T20:59:00");
        assertThat(fired.get(60).businessKey()).contains("2031-12-22T21:00:00");
        assertThat(fired).extracting(ProcessCreationRequested::businessKey).doesNotHaveDuplicates();
    }

    @Test
    void aLongGapWithNothingOnTimeStartsOnlyTheLatestMissedOccurrence() {
        var defs = List.of(definition("hourly", null, List.of(new CronSchedule("0 0 * * * *", "UTC", null))));
        scan(defs, List.of(), "2026-12-22T21:30:00Z");

        scan(defs, List.of(), "2029-06-01T10:30:00Z");

        assertThat(fired).singleElement().satisfies(p -> assertThat(p.businessKey()).contains("2029-06-01T10:00"));
    }

    // --- overlap: skip, with the process created asynchronously ---

    private final Map<String, Instant> requestedAt = new HashMap<>();
    private final Map<String, io.mateu.workflow.domain.aggregates.ProcessStatus> created = new HashMap<>();

    private void scanAsynchronously(List<WorkflowDefinition> definitions, String instant) {
        var processes = org.mockito.Mockito.mock(io.mateu.workflow.application.out.ProcessRepository.class);
        org.mockito.Mockito.when(processes.findByBusinessKey(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call ->
                java.util.Optional.ofNullable(created.get(call.<String>getArgument(0)))
                        .map(status -> io.mateu.workflow.domain.aggregates.Process.builder().id("p").status(status).build()));
        var state = new CronStarts.State(lastFireTimes, lastBusinessKeys, requestedAt);
        var now = Instant.parse(instant);
        CronStarts.fireDue(definitions, List.of(), java.util.Set.of(), fired::add, state,
                CronStarts.unfinishedIn(processes, state, java.time.Duration.ofMinutes(5), now), now);
    }

    private static List<WorkflowDefinition> everyMinute(String misfire, String overlap) {
        return List.of(definition("often", null, List.of(
                new CronSchedule("often", "0 * * * * *", "UTC", null, misfire, null, overlap))));
    }

    @Test
    void aProcessAskedForAndNotCreatedYetIsRunning() {
        var defs = everyMinute(null, "skip");
        scanAsynchronously(defs, "2026-10-14T08:00:30Z");
        scanAsynchronously(defs, "2026-10-14T08:01:00Z");
        scanAsynchronously(defs, "2026-10-14T08:02:00Z");
        scanAsynchronously(defs, "2026-10-14T08:05:59Z");
        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .containsExactly("often-cron-often-2026-10-14T08:01:00Z");
    }

    @Test
    void aProcessThatWasNeverCreatedStopsHoldingTheScheduleAfterTheGrace() {
        var defs = everyMinute(null, "skip");
        scanAsynchronously(defs, "2026-10-14T08:00:30Z");
        scanAsynchronously(defs, "2026-10-14T08:01:00Z");
        scanAsynchronously(defs, "2026-10-14T08:05:00Z");
        scanAsynchronously(defs, "2026-10-14T08:06:00Z");
        assertThat(fired).extracting(ProcessCreationRequested::businessKey).containsExactly(
                "often-cron-often-2026-10-14T08:01:00Z", "often-cron-often-2026-10-14T08:06:00Z");
    }

    @Test
    void aProcessThatWasCreatedAndFinishedLetsTheNextOccurrenceStart() {
        var defs = everyMinute(null, "skip");
        scanAsynchronously(defs, "2026-10-14T08:00:30Z");
        scanAsynchronously(defs, "2026-10-14T08:01:00Z");
        created.put("often-cron-often-2026-10-14T08:01:00Z", io.mateu.workflow.domain.aggregates.ProcessStatus.COMPLETED);
        scanAsynchronously(defs, "2026-10-14T08:02:00Z");
        assertThat(fired).hasSize(2);
    }

    @Test
    void aScanStartsOneOccurrenceAtMostWithOverlapSkip() {
        var defs = everyMinute("fireAll", "skip");
        scanAsynchronously(defs, "2026-10-14T08:00:30Z");
        scanAsynchronously(defs, "2026-10-14T12:00:30Z");
        assertThat(fired).extracting(ProcessCreationRequested::businessKey)
                .containsExactly("often-cron-often-2026-10-14T08:01:00Z");
    }

    /** The run of before is known to be going on although its variables cannot be opened. */
    @Test
    void aRunThatCannotBeOpenedStillCountsAsUnfinished() {
        var processes = org.mockito.Mockito.mock(io.mateu.workflow.application.out.ProcessRepository.class);
        org.mockito.Mockito.when(processes.findByBusinessKey("k"))
                .thenThrow(new io.mateu.workflow.crypto.VariableDecryptionException("its key is missing"));
        org.mockito.Mockito.when(processes.findAllByBusinessKey("k")).thenReturn(List.of(
                io.mateu.workflow.domain.aggregates.Process.builder().id("p")
                        .status(io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING).build()));
        var state = new CronStarts.State(new HashMap<>(), new HashMap<>(), new HashMap<>());
        assertThat(CronStarts.unfinishedIn(processes, state, java.time.Duration.ofMinutes(5), Instant.now()).test("k")).isTrue();
    }

    // --- overlap: skip in a sharded fleet: the process is not in this shard's database ---

    private final io.mateu.workflow.application.out.ProcessIndexRepository index =
            org.mockito.Mockito.mock(io.mateu.workflow.application.out.ProcessIndexRepository.class);
    private final Map<String, String> placedKeys = new HashMap<>();

    private void theIndexSays(String key, String status) {
        var at = LocalDateTime.of(2026, 10, 14, 8, 0);
        org.mockito.Mockito.when(index.findAllByBusinessKey(key)).thenReturn(List.of(
                new io.mateu.workflow.application.readmodel.ProcessIndexRow("p", key, "Often", "often", 1, status, 0, at, at,
                        null, at, "other")));
    }

    private void scanAShard(List<WorkflowDefinition> definitions, String instant) {
        var placement = new io.mateu.workflow.application.out.ProcessPlacementRepository() {
            @Override
            public java.util.Optional<String> find(String key) {
                return java.util.Optional.ofNullable(placedKeys.get(key));
            }

            @Override
            public String claim(String key, String shard) {
                return placedKeys.computeIfAbsent(key, k -> shard);
            }
        };
        var fleet = new FleetRuns(index, new org.springframework.beans.factory.support.StaticListableBeanFactory(
                Map.of("placement", placement)).getBeanProvider(io.mateu.workflow.application.out.ProcessPlacementRepository.class),
                true, "this");
        var state = new CronStarts.State(lastFireTimes, lastBusinessKeys, requestedAt);
        var now = Instant.parse(instant);
        CronStarts.fireDue(definitions, List.of(), java.util.Set.of(), fired::add, state,
                CronStarts.unfinishedIn(org.mockito.Mockito.mock(io.mateu.workflow.application.out.ProcessRepository.class),
                        state, java.time.Duration.ofMinutes(5), now, fleet), now);
    }

    @Test
    void aProcessRunningOnAnotherShardHoldsTheScheduleHoweverLongItTakes() {
        var defs = everyMinute(null, "skip");
        scanAShard(defs, "2026-10-14T08:00:30Z");
        scanAShard(defs, "2026-10-14T08:01:00Z");
        theIndexSays("often-cron-often-2026-10-14T08:01:00Z", "RUNNING");
        scanAShard(defs, "2026-10-14T09:00:00Z");
        assertThat(fired).hasSize(1);

        theIndexSays("often-cron-often-2026-10-14T08:01:00Z", "COMPLETED");
        scanAShard(defs, "2026-10-14T09:01:00Z");
        assertThat(fired).hasSize(2);
    }

    @Test
    void anIndexThatCannotBeReadSkipsAndOneThatKnowsNothingDoesNotHoldForEver() {
        var defs = everyMinute(null, "skip");
        scanAShard(defs, "2026-10-14T08:00:30Z");
        scanAShard(defs, "2026-10-14T08:01:00Z");
        org.mockito.Mockito.when(index.findAllByBusinessKey("often-cron-often-2026-10-14T08:01:00Z"))
                .thenThrow(new IllegalStateException("down"));
        scanAShard(defs, "2026-10-14T09:00:00Z");
        assertThat(fired).hasSize(1);
        org.mockito.Mockito.doReturn(List.of()).when(index).findAllByBusinessKey("often-cron-often-2026-10-14T08:01:00Z");
        scanAShard(defs, "2026-10-14T09:01:00Z");
        assertThat(fired).hasSize(2);
    }

    /** Each shard keeps its own account of a schedule: one that skipped waits for the process another one started. */
    @Test
    void anOccurrenceSkippedHereAndStartedByAnotherShardIsWaitedFor() {
        var defs = everyMinute(null, "skip");
        scanAShard(defs, "2026-10-14T08:00:30Z");
        scanAShard(defs, "2026-10-14T08:01:00Z");
        scanAShard(defs, "2026-10-14T08:02:00Z");
        // Ended just after, so the other shard, later at the same occurrence, started the next one.
        theIndexSays("often-cron-often-2026-10-14T08:01:00Z", "COMPLETED");
        placedKeys.put("often-cron-often-2026-10-14T08:02:00Z", "other");

        scanAShard(defs, "2026-10-14T08:03:00Z");
        assertThat(fired).hasSize(1);

        theIndexSays("often-cron-often-2026-10-14T08:02:00Z", "COMPLETED");
        scanAShard(defs, "2026-10-14T08:04:00Z");
        assertThat(fired).hasSize(2);
    }
}
