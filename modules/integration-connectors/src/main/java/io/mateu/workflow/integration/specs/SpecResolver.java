package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.databind.JsonNode;
import io.mateu.workflow.application.out.ImportContext;
import io.mateu.workflow.connectorgen.GenerationException;
import io.mateu.workflow.connectorgen.OpenApiSpec;
import io.mateu.workflow.connectorgen.SpecLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Finds the document an {@code openapi:} or {@code asyncapi:} reference names, in this order:
 * <ol>
 *   <li>a document attached to the import under that exact reference (an IDE test run);</li>
 *   <li>relative to the definition's file, never outside the source's root (a directory or git import);</li>
 *   <li>relative to each of {@code workflow.specs.directories};</li>
 *   <li>{@code classpath:specs/<reference>};</li>
 *   <li>an https URL, when {@code workflow.specs.allow-urls} (the default).</li>
 * </ol>
 * A relative reference never climbs out of the folder it is resolved against ({@code ../} past it, or an absolute
 * path, is refused). The document is parsed as JSON or YAML; its hash is the SHA-256 of its canonical JSON, so
 * reformatting a YAML file does not change it but any change to its content does.
 */
public class SpecResolver {

    /** A resolved document, where it was found, and its content hash. */
    public record Resolved(JsonNode document, String source, String sha256) {
    }

    private final List<Path> directories;
    private final boolean allowUrls;
    private final ClassLoader classLoader;
    private final SpecLoader loader;

    public SpecResolver(SpecsProperties properties, ClassLoader classLoader) {
        this(properties, classLoader, new SpecLoader(SpecLoader.FetchPolicy.strict()));
    }

    public SpecResolver(SpecsProperties properties, ClassLoader classLoader, SpecLoader loader) {
        var configured = properties == null ? List.<String>of() : properties.getDirectories();
        this.directories = configured.stream().filter(d -> d != null && !d.isBlank())
                .map(d -> Path.of(d.trim()).toAbsolutePath().normalize()).toList();
        this.allowUrls = properties == null || properties.isAllowUrls();
        this.classLoader = classLoader == null ? SpecResolver.class.getClassLoader() : classLoader;
        this.loader = loader;
    }

    /**
     * The document {@code reference} names.
     *
     * @param kind  "OpenAPI" or "AsyncAPI", for messages
     * @param where names the step or trigger, for messages
     * @throws IllegalStateException when it cannot be found or read (fails the import, naming {@code where})
     */
    public Resolved resolve(String reference, String kind, String where) {
        if (reference == null || reference.isBlank()) {
            throw new IllegalStateException(where + " names no " + kind + " document.");
        }
        var ref = reference.trim();
        var context = ImportContext.current().orElse(null);
        try {
            if (context != null && context.attachments().containsKey(ref)) {
                return parsed(context.attachments().get(ref), ref);
            }
            if (SpecLoader.isUrl(ref)) {
                if (!ref.toLowerCase().startsWith("https://")) {
                    throw new IllegalStateException(where + ": " + kind + " document '" + ref
                            + "' must be a relative path or an https URL.");
                }
                if (!allowUrls) {
                    throw new IllegalStateException(where + ": " + kind + " document '" + ref + "' is a URL, and"
                            + " workflow.specs.allow-urls is false: put the document in workflow.specs.directories.");
                }
                var spec = loader.load(ref);
                return new Resolved(spec.document(), spec.source(), sha256(spec.document()));
            }
            var relative = relative(ref, kind, where);
            var tried = new ArrayList<String>();
            if (context != null && context.directory() != null) {
                var found = within(context.root() != null ? context.root() : context.directory(),
                        context.directory().resolve(relative).normalize());
                if (found != null) {
                    return file(found, ref);
                }
                tried.add("next to the definition");
            }
            for (var directory : directories) {
                var found = within(directory, directory.resolve(relative).normalize());
                if (found != null) {
                    return file(found, ref);
                }
            }
            if (!directories.isEmpty()) {
                tried.add("workflow.specs.directories");
            }
            var resource = "specs/" + relative.toString().replace('\\', '/');
            try (InputStream in = classLoader.getResourceAsStream(resource)) {
                if (in != null) {
                    return parsed(new String(in.readNBytes(SpecLoader.MAX_BYTES + 1), StandardCharsets.UTF_8), ref);
                }
            }
            tried.add("classpath:specs/");
            throw new IllegalStateException(where + ": " + kind + " document '" + ref + "' not found (looked "
                    + String.join(", ", tried) + ").");
        } catch (GenerationException e) {
            throw new IllegalStateException(where + ": " + kind + " document '" + ref + "': " + e.getMessage(), e);
        } catch (IOException e) {
            throw new IllegalStateException(where + ": could not read " + kind + " document '" + ref + "': "
                    + e.getMessage(), e);
        }
    }

    private static Path relative(String ref, String kind, String where) {
        Path path;
        try {
            path = Path.of(ref).normalize();
        } catch (RuntimeException e) {
            throw new IllegalStateException(where + ": " + kind + " document '" + ref + "' is not a valid path.");
        }
        if (path.isAbsolute() || path.startsWith("..") || ref.startsWith("/") || ref.contains(":")) {
            throw new IllegalStateException(where + ": " + kind + " document '" + ref + "' must be a relative path"
                    + " (under the definition's folder, a spec directory or classpath:specs/) or an https URL.");
        }
        return path;
    }

    private static Path within(Path base, Path candidate) {
        return candidate.startsWith(base) && Files.isRegularFile(candidate) ? candidate : null;
    }

    private static Resolved file(Path file, String ref) throws IOException {
        if (Files.size(file) > SpecLoader.MAX_BYTES) {
            throw new IllegalStateException(ref + " is larger than " + SpecLoader.MAX_BYTES + " bytes.");
        }
        return parsed(Files.readString(file, StandardCharsets.UTF_8), ref);
    }

    private static Resolved parsed(String text, String ref) {
        if (text.length() > SpecLoader.MAX_BYTES) {
            throw new IllegalStateException(ref + " is larger than " + SpecLoader.MAX_BYTES + " bytes.");
        }
        OpenApiSpec spec = SpecLoader.parse(text, ref, null);
        return new Resolved(spec.document(), ref, sha256(spec.document()));
    }

    static String sha256(JsonNode document) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(String.valueOf(document).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
