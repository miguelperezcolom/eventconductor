package io.mateu.workflow.integration.connectors;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Fills a {@link ConnectorRegistry} from where connectors live:
 * <ol>
 *   <li>the classpath, {@code connectors/**}{@code /*.ecconnector} in every jar — how a connector pack (a jar of
 *       {@code .ecconnector} resources) or the application's own {@code src/main/resources/connectors} contribute;</li>
 *   <li>the directories in {@code workflow.connectors.directories}, walked for {@code *.ecconnector}.</li>
 * </ol>
 * A file that does not load is logged and recorded, never fatal: a broken connector fails the definitions that
 * name it (with its problems in the message), not the engine.
 */
@Slf4j
public class ConnectorLoader {

    /** {@code slack.ecconnector.yaml} (and {@code .yml}) is what new files are written as; the bare {@code .ecconnector} still loads. */
    public static final List<String> CLASSPATH_PATTERNS = List.of(
            "classpath*:connectors/**/*.ecconnector.yaml", "classpath*:connectors/**/*.ecconnector.yml",
            "classpath*:connectors/**/*.ecconnector");
    public static final String SUFFIX = ".ecconnector";

    /** Whether a file name is a connector's: {@code .ecconnector.yaml}, {@code .ecconnector.yml} or {@code .ecconnector}. */
    public static boolean isConnectorFile(String name) {
        return io.mateu.workflow.analysis.EcFileKinds.declares(name, io.mateu.workflow.analysis.EcFileKinds.Kind.CONNECTOR);
    }
    /** A connector file is small; anything bigger is not one. */
    static final long MAX_BYTES = 1_000_000;

    private final ConnectorRegistry registry;

    public ConnectorLoader(ConnectorRegistry registry) {
        this.registry = registry;
    }

    /** Loads the classpath's connectors, then each directory's; returns how many were registered. */
    public int load(ClassLoader classLoader, List<String> directories) {
        int loaded = loadClasspath(classLoader);
        for (var directory : directories == null ? List.<String>of() : directories) {
            loaded += loadDirectory(Path.of(directory));
        }
        return loaded;
    }

    int loadClasspath(ClassLoader classLoader) {
        var found = new java.util.ArrayList<Resource>();
        var resolver = new PathMatchingResourcePatternResolver(classLoader);
        for (var pattern : CLASSPATH_PATTERNS) {
            try {
                found.addAll(List.of(resolver.getResources(pattern)));
            } catch (IOException e) {
                log.warn("Could not scan the classpath for connectors ({}): {}", pattern, e.toString());
            }
        }
        Resource[] resources = found.toArray(Resource[]::new);
        int loaded = 0;
        for (var resource : Stream.of(resources).sorted(Comparator.comparing(ConnectorLoader::describe)).toList()) {
            try (var in = resource.getInputStream()) {
                var bytes = in.readNBytes((int) MAX_BYTES + 1);
                loaded += register(new String(bytes, StandardCharsets.UTF_8), describe(resource), bytes.length);
            } catch (IOException e) {
                fail(describe(resource), List.of("could not be read: " + e));
            }
        }
        return loaded;
    }

    int loadDirectory(Path directory) {
        if (!Files.isDirectory(directory)) {
            log.warn("workflow.connectors.directories: {} is not a directory — no connectors loaded from it.", directory);
            return 0;
        }
        List<Path> files;
        try (var walk = Files.walk(directory)) {
            files = walk.filter(Files::isRegularFile).filter(file -> isConnectorFile(file.getFileName().toString()))
                    .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not scan " + directory + " for connectors", e);
        }
        int loaded = 0;
        for (var file : files) {
            try {
                var size = Files.size(file);
                var text = size > MAX_BYTES ? "" : Files.readString(file, StandardCharsets.UTF_8);
                loaded += register(text, file.toString(), size);
            } catch (IOException e) {
                fail(file.toString(), List.of("could not be read: " + e));
            }
        }
        return loaded;
    }

    private int register(String text, String location, long size) {
        if (size > MAX_BYTES) {
            fail(location, List.of("is larger than " + MAX_BYTES + " bytes."));
            return 0;
        }
        try {
            var connector = ConnectorParser.parse(text, location);
            registry.register(connector);
            log.info("Loaded connector {} ({} operations) from {}", connector.ref(),
                    connector.operations() == null ? 0 : connector.operations().size(), location);
            return 1;
        } catch (ConnectorException e) {
            fail(location, e.problems());
            return 0;
        }
    }

    private void fail(String location, List<String> problems) {
        log.error("Connector {} was not loaded: {}", location, String.join(" ", problems));
        registry.failed(location, problems);
    }

    private static String describe(Resource resource) {
        try {
            return resource.getURL().toString();
        } catch (IOException e) {
            return resource.getDescription();
        }
    }
}
