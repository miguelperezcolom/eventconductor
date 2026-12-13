package io.mateu.workflow.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/**
 * The {@code connectors/**}{@code /*.ecconnector} resources on a class loader — a directory (tests, an exploded
 * build) or a jar (a connector pack added to the plugin's dependencies) — parsed. What does not parse is skipped:
 * validating connectors is {@link SpecValidator.Kind#CONNECTOR}'s business, this only makes them nameable.
 */
final class ClasspathConnectors {

    private static final YAMLMapper YAML = new YAMLMapper();
    static final String SUFFIX = ".ecconnector";

    /** {@code slack.ecconnector.yaml} / {@code .yml}, or the older bare {@code slack.ecconnector}. */
    static boolean isConnectorFile(String name) {
        return io.mateu.workflow.analysis.EcFileKinds.declares(name, io.mateu.workflow.analysis.EcFileKinds.Kind.CONNECTOR);
    }

    static List<JsonNode> scan(ClassLoader classLoader) {
        var found = new ArrayList<JsonNode>();
        try {
            for (URL root : Collections.list(classLoader.getResources("connectors"))) {
                if ("file".equals(root.getProtocol())) {
                    try (Stream<Path> walk = Files.walk(Path.of(root.toURI()))) {
                        for (Path file : walk.filter(path -> isConnectorFile(path.getFileName().toString())).sorted().toList()) {
                            read(Files.newInputStream(file), found);
                        }
                    }
                } else if ("jar".equals(root.getProtocol())) {
                    var connection = (JarURLConnection) root.openConnection();
                    connection.setUseCaches(false);
                    try (var jar = connection.getJarFile()) {
                        var names = Collections.list(jar.entries()).stream().map(java.util.zip.ZipEntry::getName)
                                .filter(name -> name.startsWith("connectors/") && isConnectorFile(name)).sorted().toList();
                        for (String name : names) {
                            read(jar.getInputStream(jar.getEntry(name)), found);
                        }
                    }
                }
            }
        } catch (IOException | URISyntaxException | RuntimeException e) {
            // Nothing nameable from the classpath: a step that names an operation is then reported as unknown.
        }
        return found;
    }

    private static void read(InputStream in, List<JsonNode> found) throws IOException {
        try (in) {
            found.add(YAML.readTree(in));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            // reported when the file is validated
        }
    }

    private ClasspathConnectors() {
    }
}
