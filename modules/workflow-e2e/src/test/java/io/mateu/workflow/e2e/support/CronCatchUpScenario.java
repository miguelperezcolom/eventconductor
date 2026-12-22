package io.mateu.workflow.e2e.support;

import io.mateu.workflow.application.out.CronScheduleRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.domain.aggregates.CronFileSchedule;
import io.mateu.workflow.domain.aggregates.CronSchedule;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import io.mateu.workflow.time.EngineClock;
import org.springframework.context.ApplicationContext;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A schedule's catch-up and overlap, driven scan by scan with the engine clock moved: occurrences missed while
 * no node scanned start the latest once (the default {@code misfire: fireOnce}), and with {@code overlap: skip}
 * an occurrence is left out while the run the schedule started last is still going. Where the engine keeps
 * cron state in its database, that state outlives the node: the scheduler's memory is wiped between scans, as
 * a restart or a move to another pod would.
 */
public final class CronCatchUpScenario {

    private static final String SOURCE = "cron-catch-up-test";
    private static final String KEY = "cron-catch-up-cron-cron-catch-up-hourly-";

    private final ApplicationContext context;
    private final CronScheduleRepository schedules;
    private final ProcessRepository processes;
    private final boolean durable;

    public CronCatchUpScenario(ApplicationContext context, boolean durable) {
        this.context = context;
        this.schedules = context.getBean(CronScheduleRepository.class);
        this.processes = context.getBean(ProcessRepository.class);
        this.durable = durable;
    }

    private SchedulerPass cron() {
        return context.getBeansOfType(SchedulerPass.class).values().stream()
                .filter(pass -> pass.getClass().getSimpleName().contains("CronStartScheduler"))
                .findFirst().orElseThrow();
    }

    private static void at(String instant) {
        EngineClock.set(Clock.offset(Clock.system(ZoneOffset.UTC), Duration.between(Instant.now(), Instant.parse(instant))));
    }

    private void scanAt(String instant) {
        at(instant);
        cron().runOnce();
    }

    /** What a restart does to the scheduler: everything it kept in memory is gone. */
    @SuppressWarnings("unchecked")
    private void forget() {
        var pass = cron();
        for (Class<?> type = pass.getClass(); type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Map.class.isAssignableFrom(field.getType())) {
                    try {
                        field.setAccessible(true);
                        ((Map<Object, Object>) field.get(pass)).clear();
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        }
    }

    public void run() {
        try {
            schedules.replace(SOURCE, List.of(new CronFileSchedule(SOURCE, 0, "cron-catch-up",
                    new CronSchedule("cron-catch-up-hourly", "0 0 * * * *", "UTC", null, null, null, "skip"))));

            scanAt("2031-03-04T08:30:00Z");                  // tracked from here
            if (durable) {
                forget();                                      // the node restarts…
            }
            scanAt("2031-03-04T12:30:00Z");                  // …and nobody scanned 09:00 to 12:00

            await().atMost(Duration.ofSeconds(15)).until(() -> processes.findByBusinessKey(KEY + "2031-03-04T12:00:00Z").isPresent());
            if (durable) {
                // Missed occurrences start the latest, once.
                for (var hour : List.of("09", "10", "11")) {
                    assertThat(processes.findByBusinessKey(KEY + "2031-03-04T" + hour + ":00:00Z")).isEmpty();
                }
            }

            // The 12:00 run waits for its message: at 13:00 it has not finished, so 13:00 is skipped.
            if (durable) {
                forget();
            }
            scanAt("2031-03-04T13:00:05Z");
            scanAt("2031-03-04T13:00:10Z");
            assertThat(processes.findByBusinessKey(KEY + "2031-03-04T13:00:00Z")).isEmpty();
        } finally {
            schedules.replace(SOURCE, List.of());
            EngineClock.reset();
        }
    }
}
