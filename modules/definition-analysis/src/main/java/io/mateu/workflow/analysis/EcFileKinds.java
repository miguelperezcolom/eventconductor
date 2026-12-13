package io.mateu.workflow.analysis;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * What kind of EventConductor file a name says it is.
 *
 * <p>Every kind has a suffix of its own that editors already read as YAML — {@code order.ec.yaml},
 * {@code charge.ectask.yaml}, {@code checkout.ecform.yaml}, {@code slack.ecconnector.yaml},
 * {@code pricing.ecrule.yaml} (and the {@code .yml} twins) — besides the older bare extensions
 * ({@code .ec}, {@code .ectask}, {@code .ecform}, {@code .ecconnector}, {@code .ecrule}), which keep
 * working. A plain {@code .yaml}/{@code .yml}/{@code .json} says nothing: it is whatever the directory
 * it was found in holds.
 *
 * <p>The point of the explicit suffixes is that a file never changes kind by where it lands: an
 * importer accepts its own kind and plain files, and skips a file that says it is another kind — a
 * {@code charge.ectask.yaml} left among the workflows is not imported as a broken workflow.
 */
public final class EcFileKinds {

    /** The kinds of EventConductor files. */
    public enum Kind {
        WORKFLOW(".ec", ".workflow"),
        TASK(".ectask"),
        FORM(".ecform"),
        CONNECTOR(".ecconnector"),
        RULE(".ecrule");

        private final List<String> markers;

        Kind(String... markers) {
            this.markers = List.of(markers);
        }

        /** The suffixes that mark a file as this kind: {@code .ectask}, {@code .ectask.yaml}, {@code .ectask.yml}… */
        public List<String> suffixes() {
            var all = new java.util.ArrayList<String>();
            for (var marker : markers) {
                all.add(marker + ".yaml");
                all.add(marker + ".yml");
                // A bare ".workflow" was never an extension: only ".workflow.yaml" / ".workflow.yml".
                if (!marker.equals(".workflow")) all.add(marker);
            }
            return List.copyOf(all);
        }

        /** The suffix new files of this kind are written with: {@code .ectask.yaml}, {@code .ec.yaml}… */
        public String preferredSuffix() {
            return markers.get(0) + ".yaml";
        }
    }

    private EcFileKinds() {
    }

    /** The kind the name declares by its suffix, or empty for a plain {@code .yaml}/{@code .yml}/{@code .json}. */
    public static Optional<Kind> declaredKind(String fileName) {
        if (fileName == null) return Optional.empty();
        var name = fileName.toLowerCase(Locale.ROOT);
        Kind best = null;
        int bestLength = 0;
        for (var kind : Kind.values()) {
            for (var suffix : kind.suffixes()) {
                if (name.endsWith(suffix) && name.length() > suffix.length() && suffix.length() > bestLength) {
                    best = kind;
                    bestLength = suffix.length();
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** Whether the name declares a kind other than {@code own}: an importer of {@code own} skips it. */
    public static boolean declaresOtherKind(String fileName, Kind own) {
        return declaredKind(fileName).filter(kind -> kind != own).isPresent();
    }

    /** Whether the name declares {@code kind} by its suffix. */
    public static boolean declares(String fileName, Kind kind) {
        return declaredKind(fileName).filter(k -> k == kind).isPresent();
    }

    /**
     * The name without its kind suffix ({@code charge.ectask.yaml} → {@code charge}); a plain file
     * loses its {@code .yaml}/{@code .yml}/{@code .json}. Anything else is returned as it is.
     */
    public static String baseName(String fileName) {
        if (fileName == null) return null;
        var lower = fileName.toLowerCase(Locale.ROOT);
        String longest = "";
        for (var kind : Kind.values()) {
            for (var suffix : kind.suffixes()) {
                if (lower.endsWith(suffix) && suffix.length() > longest.length() && lower.length() > suffix.length()) {
                    longest = suffix;
                }
            }
        }
        if (longest.isEmpty()) {
            for (var plain : List.of(".yaml", ".yml", ".json")) {
                if (lower.endsWith(plain) && lower.length() > plain.length()) longest = plain;
            }
        }
        return fileName.substring(0, fileName.length() - longest.length());
    }
}
