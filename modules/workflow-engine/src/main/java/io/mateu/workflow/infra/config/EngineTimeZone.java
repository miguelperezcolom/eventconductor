package io.mateu.workflow.infra.config;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.time.Moments;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.ZoneId;

/**
 * {@code workflow.time.zone}: the zone in which a date without one is read — an {@code untilVariable}
 * holding {@code 2026-08-01}, a moment that names no {@code zone}. Unset, it is the JVM's zone, which
 * is what such dates have always meant. Set it explicitly where the servers' zone is not the
 * business's (a cluster in UTC booking hotels in Madrid).
 */
@Component
@Slf4j
public class EngineTimeZone {

    public EngineTimeZone(@Value("${workflow.time.zone:}") String zone) {
        Moments.setDefaultZone(zone == null || zone.isBlank() ? null : ZoneId.of(zone.trim()));
        warnOfClockChanges(EngineClock.zone());
    }

    /**
     * The engine stores its moments as local time of the JVM's zone. Where that zone changes its clocks, a moment
     * within the hour repeated in autumn is one of two, and what waits for it may end up to an hour late.
     *
     * @return whether it warned
     */
    static boolean warnOfClockChanges(ZoneId jvmZone) {
        if (jvmZone.getRules().nextTransition(EngineClock.instant()) == null) {
            return false;
        }
        log.warn("The JVM's time zone, {}, changes its clocks. Due moments are stored as local time, so in the hour that"
                + " is repeated when the clocks go back a timer, timeout or window can end up to an hour late. Run every"
                + " node with -Duser.timezone=UTC, and set workflow.time.zone={} if dates without a zone are to be read"
                + " in it. On an installation with waiting processes read 'The server's time zone' in the guide"
                + " Scheduling & Deadlines first.", jvmZone, jvmZone);
        return true;
    }
}
