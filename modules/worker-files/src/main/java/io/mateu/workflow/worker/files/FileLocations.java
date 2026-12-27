package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskFailure;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The named directories jobs read from and write to. A file is always a <b>bare name</b> resolved inside
 * one of them: no separators, no {@code ..}, nothing hidden — a name taken from a process variable (and so,
 * possibly, from an event or a caller) can never reach outside its location.
 */
public class FileLocations {

    /** Letters, digits, {@code . _ - } and spaces; not starting with a dot. */
    static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9_\\-][A-Za-z0-9_.\\- ]{0,254}");

    private final Map<String, Path> roots = new LinkedHashMap<>();

    public FileLocations(Map<String, FilesWorkerProperties.Location> locations) {
        if (locations != null) {
            locations.forEach((name, location) -> {
                if (location == null || location.getPath() == null || location.getPath().isBlank()) {
                    throw new IllegalArgumentException("workflow.files.locations." + name + ".path is required");
                }
                roots.put(name, Path.of(location.getPath()).toAbsolutePath().normalize());
            });
        }
    }

    public boolean has(String location) {
        return location != null && roots.containsKey(location);
    }

    /** The location's directory; a missing directory is retryable (a volume not mounted yet). */
    public Path root(String location) {
        var root = roots.get(location);
        if (root == null) {
            throw new IllegalArgumentException("no location '" + location + "' under workflow.files.locations");
        }
        if (!Files.isDirectory(root)) {
            throw new TaskFailure("LOCATION_UNAVAILABLE", "location '" + location + "' (" + root + ") is not a directory");
        }
        return root;
    }

    /** A bare file name inside the location; anything else is a non-retryable {@code BAD_FILE_NAME}. */
    public Path resolve(String location, String fileName) {
        if (fileName == null || !FILE_NAME.matcher(fileName).matches() || fileName.contains("..")) {
            throw new TaskFailure("BAD_FILE_NAME", "'" + fileName + "' is not a bare file name"
                    + " (letters, digits, '.', '_', '-', spaces; no path)", false);
        }
        var root = root(location);
        var file = root.resolve(fileName).normalize();
        if (!root.equals(file.getParent())) {
            throw new TaskFailure("BAD_FILE_NAME", "'" + fileName + "' is outside location '" + location + "'", false);
        }
        confined(location, root, file);
        return file;
    }

    /**
     * The same file with its links followed, to open with {@code NOFOLLOW_LINKS}. A file that is not there
     * comes back as {@link #resolve} gives it.
     */
    public Path readable(String location, String fileName) {
        return confined(location, root(location), resolve(location, fileName));
    }

    /** The location itself may be a link; what it holds has to be inside the directory that link leads to. */
    private static Path confined(String location, Path root, Path file) {
        Path real;
        try {
            real = file.toRealPath();
        } catch (IOException e) {
            return file; // not there, or a link that leads nowhere
        }
        try {
            if (real.startsWith(root.toRealPath())) {
                return real;
            }
        } catch (IOException e) {
            throw new TaskFailure("LOCATION_UNAVAILABLE", "location '" + location + "' (" + root + ") cannot be read: " + e);
        }
        throw new TaskFailure("BAD_FILE_NAME", "'" + file.getFileName() + "' is outside location '" + location + "'", false);
    }
}
