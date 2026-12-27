package io.mateu.workflow.trigger.files;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * File drops: directories watched for new files, each file handed to the engine as a domain event.
 *
 * <pre>
 *   workflow:
 *     files:
 *       drops:
 *         partner-orders: { path: /data/inbox/partner, pattern: "*.csv", every: PT30S }
 * </pre>
 *
 * A definition starts on it with an ordinary trigger:
 *
 * <pre>
 *   triggers:
 *     - id: partner-file
 *       destination: files
 *       type: eventconductor.file.arrived
 *       filter: "data.drop == 'partner-orders'"
 *       variables: { fileName: "${data.name}" }
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.files")
public class FileDropProperties {

    /** The watched directories, by name (the event's {@code data.drop}). */
    private Map<String, Drop> drops = new LinkedHashMap<>();

    public Map<String, Drop> getDrops() { return drops; }
    public void setDrops(Map<String, Drop> drops) { this.drops = drops; }

    public enum Claim {
        /**
         * The file stays where it is; the event's receipt (source + id = name, size, modification time)
         * makes a file seen again on the next look a duplicate. The definition moves it when done — the
         * Automation Studio way (a worker-files transfer to an archive).
         */
        NONE,
        /**
         * The file is moved into the {@code claimed} sub-directory before the event is sent: with several
         * engine pods on a shared volume only one wins the rename. {@code data.path} is the claimed file, and
         * {@code data.file} its name there: the file's own, or one made from it when that one is still taken.
         */
        MOVE
    }

    public static class Drop {
        /** The directory watched. */
        private String path;
        /** A glob on the file name ({@code *.csv}, {@code orders-*.{csv,gz}}); hidden files never match. */
        private String pattern = "*";
        /** How often it is looked at. */
        private Duration every = Duration.ofSeconds(30);
        /** A file is taken only once it has not changed for this long — still being written otherwise. */
        private Duration settle = Duration.ofSeconds(5);
        /** The event destination; triggers name it. */
        private String destination = "files";
        private Claim claim = Claim.NONE;
        /** For {@code claim: move}: the sub-directory claimed files go to. */
        private String claimed = "claimed";
        /** At most this many new files per look, oldest first; the ones the engine already took do not count. */
        private int maxPerPoll = 100;
        /**
         * Optional: the worker-files location that is this directory, carried as {@code data.location} so
         * a definition can hand it on.
         */
        private String location;

        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
        public String getPattern() { return pattern; }
        public void setPattern(String pattern) { this.pattern = pattern; }
        public Duration getEvery() { return every; }
        public void setEvery(Duration every) { this.every = every; }
        public Duration getSettle() { return settle; }
        public void setSettle(Duration settle) { this.settle = settle; }
        public String getDestination() { return destination; }
        public void setDestination(String destination) { this.destination = destination; }
        public Claim getClaim() { return claim; }
        public void setClaim(Claim claim) { this.claim = claim; }
        public String getClaimed() { return claimed; }
        public void setClaimed(String claimed) { this.claimed = claimed; }
        public int getMaxPerPoll() { return maxPerPoll; }
        public void setMaxPerPoll(int maxPerPoll) { this.maxPerPoll = maxPerPoll; }
        public String getLocation() { return location; }
        public void setLocation(String location) { this.location = location; }
    }
}
