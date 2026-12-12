package io.mateu.workflow.application.out;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Where the definition being imported comes from, for the {@link WorkflowDefinitionExpander}s that read files
 * it refers to (an {@code openapi:} or {@code asyncapi:} specification): a directory or git import knows the
 * file's folder and the source's root; an IDE test run attaches the specifications it read next to the file.
 * Bound for the duration of one import on the importing thread ({@link #with}); outside it, {@link #current}
 * is empty and an expander falls back to its configured locations.
 *
 * @param root        the source's root directory (a referenced file must stay inside it); null when unknown
 * @param directory   the directory of the definition's file, which a relative reference resolves against
 * @param attachments documents sent with the definition, by the reference the definition uses
 */
public record ImportContext(Path root, Path directory, Map<String, String> attachments) {

    private static final ThreadLocal<ImportContext> CURRENT = new ThreadLocal<>();

    public ImportContext {
        root = root == null ? null : root.toAbsolutePath().normalize();
        directory = directory == null ? root : directory.toAbsolutePath().normalize();
        attachments = attachments == null ? Map.of() : Map.copyOf(new LinkedHashMap<>(attachments));
    }

    /** Documents attached to a definition that has no file (an IDE test run). */
    public static ImportContext attached(Map<String, String> attachments) {
        return new ImportContext(null, null, attachments);
    }

    /** The context of the import running on this thread, if any. */
    public static Optional<ImportContext> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    /** Runs {@code work} with {@code context} as the current one, restoring the previous afterwards. */
    public static <T> T with(ImportContext context, Supplier<T> work) {
        var previous = CURRENT.get();
        CURRENT.set(context);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }
}
