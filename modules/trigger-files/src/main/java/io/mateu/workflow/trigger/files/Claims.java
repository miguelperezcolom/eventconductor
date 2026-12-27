package io.mateu.workflow.trigger.files;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.time.EngineClock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * The {@code claimed} directory of a drop ({@code claim: move}).
 *
 * <p>A claim is a hidden note, {@code .<hash of the name>.claim}, written before the file is moved in and deleted
 * once the engine has the file. Creating it is what reserves the name: it fails when the note exists, so nodes that
 * share the directory never move two files to one name, and nobody's file is ever replaced. A note left behind is a
 * file whose node died before it was handed over.
 */
final class Claims {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Claims.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS").withZone(ZoneOffset.UTC);
    /** The longest file name the common file systems take, in bytes. */
    private static final int MAX_NAME = 255;
    /** A note is another node's work in progress until it is this old. */
    static final Duration GRACE = Duration.ofMinutes(1);

    private final Path directory;

    Claims(Path directory) {
        this.directory = directory;
    }

    /** A claimed file: where it is, its note, and what it was in the drop. */
    record Claim(Path file, Path note, String name, long size, Instant modified) {
    }

    /** Moves {@code file} into the directory; null when it is no longer there (another node took it). */
    Claim claim(Path file, String name, long size, Instant modified) throws IOException {
        Files.createDirectories(directory);
        for (int attempt = 0; ; attempt++) {
            var target = directory.resolve(candidateName(name, modified, attempt));
            var claim = new Claim(target, noteOf(target), name, size, modified);
            try {
                write(claim);
            } catch (FileAlreadyExistsException reserved) {
                continue;
            }
            if (Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(claim.note());
                continue;
            }
            try {
                try {
                    Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(file, target);
                }
                return claim;
            } catch (NoSuchFileException lost) {
                Files.deleteIfExists(claim.note());
                return null;
            } catch (IOException e) {
                Files.deleteIfExists(claim.note());
                throw e;
            }
        }
    }

    /** The engine has the file: it stays here, and nothing is owed to it. */
    void done(Claim claim) {
        try {
            Files.deleteIfExists(claim.note());
        } catch (IOException e) {
            // Handed over again after GRACE, and a duplicate then.
            log.warn("Could not delete {}", claim.note(), e);
        }
    }

    /**
     * Puts the file back in the drop. When another of its name is there by now, or the file system cannot do it
     * without the risk of replacing one, it stays here with its note and is handed over from here.
     */
    void giveBack(Claim claim, Path drop) {
        try {
            // A link and not a move: it fails if the name is taken, where a move would replace the file.
            Files.createLink(drop.resolve(claim.name()), claim.file());
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            log.info("{} is not put back as {} ({}); it is handed over again from there", claim.file(), claim.name(),
                    e.toString());
            return;
        }
        try {
            Files.deleteIfExists(claim.file());
            Files.deleteIfExists(claim.note());
        } catch (IOException e) {
            log.warn("Could not delete {} after putting it back", claim.file(), e);
        }
    }

    /** The files whose claim is older than {@link #GRACE}; the notes of files that are not here are deleted. */
    List<Claim> abandoned(Path drop, Instant now) throws IOException {
        var claims = new ArrayList<Claim>();
        if (!Files.isDirectory(directory)) {
            return claims;
        }
        try (var notes = Files.newDirectoryStream(directory, ".*.claim")) {
            for (var note : notes) {
                try {
                    var node = read(note);
                    if (!node.hasNonNull("file")) {
                        // Cut while it was written, so its file was never moved. Or being written right now.
                        if (Files.getLastModifiedTime(note).toInstant().isBefore(Instant.now().minus(GRACE))) {
                            Files.deleteIfExists(note);
                        }
                        continue;
                    }
                    if (instant(node, "claimedAt").plus(GRACE).isAfter(now)) {
                        continue;
                    }
                    var file = directory.resolve(Path.of(node.path("file").asText()).getFileName());
                    var claim = new Claim(file, note, node.path("name").asText(), node.path("size").asLong(),
                            instant(node, "modifiedAt"));
                    if (Files.exists(file) && !cut(claim, drop)) {
                        claims.add(claim);
                    } else {
                        Files.deleteIfExists(note);
                    }
                } catch (NoSuchFileException finished) {
                    // its node has just finished with it
                } catch (IOException | RuntimeException e) {
                    log.warn("Could not read {}", note, e);
                }
            }
        }
        return claims;
    }

    /**
     * Whether the file here is half a copy — {@code claimed} on another file system, its node dead while it copied:
     * the whole one is then still in the drop, and is claimed again.
     */
    private static boolean cut(Claim claim, Path drop) throws IOException {
        var original = drop.resolve(Path.of(claim.name()).getFileName());
        return Files.size(claim.file()) != claim.size() && Files.isRegularFile(original)
                && Files.size(original) == claim.size()
                && Files.getLastModifiedTime(original).toInstant().equals(claim.modified());
    }

    private static JsonNode read(Path note) throws IOException {
        try {
            return JSON.readTree(Files.readString(note));
        } catch (com.fasterxml.jackson.core.JsonProcessingException cut) {
            return JSON.missingNode();
        }
    }

    private static Instant instant(JsonNode node, String field) {
        return Instant.parse(node.path(field).asText());
    }

    private static void write(Claim claim) throws IOException {
        var note = JSON.createObjectNode();
        note.put("file", claim.file().getFileName().toString());
        note.put("name", claim.name());
        note.put("size", claim.size());
        note.put("modifiedAt", claim.modified().toString());
        note.put("claimedAt", EngineClock.instant().toString());
        Files.writeString(claim.note(), note.toString(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    private static Path noteOf(Path target) {
        try {
            // Hashed: the name itself may already be as long as the file system allows.
            var hash = MessageDigest.getInstance("SHA-256")
                    .digest(target.getFileName().toString().getBytes(StandardCharsets.UTF_8));
            return target.resolveSibling("." + HexFormat.of().formatHex(hash, 0, 16) + ".claim");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code orders.csv}, then {@code orders-20261201095900000.csv} (when it was last changed), then {@code …-2.csv}… */
    static String candidateName(String name, Instant modified, int attempt) {
        if (attempt == 0) {
            return name;
        }
        var suffix = "-" + STAMP.format(modified) + (attempt == 1 ? "" : "-" + attempt);
        int dot = name.indexOf('.', 1);
        var stem = dot < 0 ? name : name.substring(0, dot);
        var extension = dot < 0 ? "" : name.substring(dot);
        while ((stem + suffix + extension).getBytes(StandardCharsets.UTF_8).length > MAX_NAME && stem.length() > 1) {
            stem = stem.substring(0, stem.offsetByCodePoints(stem.length(), -1));
        }
        return stem + suffix + extension;
    }
}
