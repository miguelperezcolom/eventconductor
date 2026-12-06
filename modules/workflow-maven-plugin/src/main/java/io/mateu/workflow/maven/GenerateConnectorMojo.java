package io.mateu.workflow.maven;

import io.mateu.workflow.connectorgen.ConnectorGeneratorCli;
import io.mateu.workflow.connectorgen.GenerationException;
import io.mateu.workflow.connectorgen.GenerationOptions;
import io.mateu.workflow.connectorgen.OpenApiConnectorGenerator;
import io.mateu.workflow.connectorgen.SpecLoader;
import java.io.File;
import java.nio.file.Path;
import java.util.List;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugin.MojoFailureException;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;

/**
 * Generates an {@code .ecconnector} from an OpenAPI 3.x document — a file or an https URL — into
 * {@code src/main/resources/connectors/<id>.ecconnector}, where the engine and {@code validate} find it:
 *
 * <pre>
 * mvn io.mateu.workflow:workflow-maven-plugin:generate-connector \
 *     -Deventconductor.connector.spec=openapi.yaml -Deventconductor.connector.id=stripe \
 *     -Deventconductor.connector.operations=createCustomer,createPaymentIntent
 * </pre>
 *
 * A one-off, run by hand (it has no default phase, and needs no project): the file it writes is an
 * editable starting point and the source of truth from then on, so an existing file is never replaced
 * unless {@code force}. A URL is fetched as untrusted input: https only, public hosts only, redirects
 * checked again, size-capped — see {@link SpecLoader}.
 */
@Mojo(name = "generate-connector", requiresProject = false, threadSafe = true)
public class GenerateConnectorMojo extends AbstractMojo {

    /** The OpenAPI 3.x document: a file path or an https URL (JSON or YAML). */
    @Parameter(property = "eventconductor.connector.spec", required = true)
    private String spec;

    /** The connector id; by default made from the document's title. */
    @Parameter(property = "eventconductor.connector.id")
    private String id;

    /** The connector version. */
    @Parameter(property = "eventconductor.connector.version", defaultValue = "1")
    private int connectorVersion;

    /** The connector title; by default the document's. */
    @Parameter(property = "eventconductor.connector.title")
    private String title;

    /** The API's base URL; by default the document's first server. */
    @Parameter(property = "eventconductor.connector.baseUrl")
    private String baseUrl;

    /** Only these operations (comma-separated operationIds, or generated names). */
    @Parameter(property = "eventconductor.connector.operations")
    private String operations;

    /** Only operations with one of these tags (comma-separated). */
    @Parameter(property = "eventconductor.connector.tags")
    private String tags;

    /** Only operations under these paths (comma-separated globs; {@code *} matches anything). */
    @Parameter(property = "eventconductor.connector.paths")
    private String paths;

    /** Keep operations the document marks deprecated. */
    @Parameter(property = "eventconductor.connector.includeDeprecated", defaultValue = "false")
    private boolean includeDeprecated;

    /** At most this many outputs per operation (the response's top-level properties, required first). */
    @Parameter(property = "eventconductor.connector.maxOutputs", defaultValue = "" + GenerationOptions.DEFAULT_MAX_OUTPUTS)
    private int maxOutputs;

    /** Where the {@code <id>.ecconnector} is written. */
    @Parameter(property = "eventconductor.connector.outputDirectory",
            defaultValue = "${basedir}/src/main/resources/connectors")
    private File outputDirectory;

    /** Replace an existing file (which may hold your edits). */
    @Parameter(property = "eventconductor.connector.force", defaultValue = "false")
    private boolean force;

    /** Fetch a plain-http URL. */
    @Parameter(property = "eventconductor.connector.allowHttp", defaultValue = "false")
    private boolean allowHttp;

    /** Fetch from a host on a loopback, private or link-local address (an internal API's document). */
    @Parameter(property = "eventconductor.connector.allowInternalHosts", defaultValue = "false")
    private boolean allowInternalHosts;

    @Override
    public void execute() throws MojoExecutionException, MojoFailureException {
        GenerationOptions options;
        try {
            options = new GenerationOptions(blankToNull(id), connectorVersion, blankToNull(title), blankToNull(baseUrl),
                    ConnectorGeneratorCli.set(operations), ConnectorGeneratorCli.set(tags),
                    List.copyOf(ConnectorGeneratorCli.set(paths)), includeDeprecated, maxOutputs);
        } catch (IllegalArgumentException e) {
            throw new MojoFailureException(e.getMessage());
        }
        try {
            var loaded = new SpecLoader(new SpecLoader.FetchPolicy(allowHttp, allowInternalHosts)).load(spec);
            var generated = OpenApiConnectorGenerator.generate(loaded, options);
            Path target = outputDirectory.toPath().resolve(generated.fileName());
            ConnectorGeneratorCli.write(target, generated.text(), force);
            var count = ((java.util.Map<?, ?>) generated.document().get("operations")).size();
            getLog().info("Wrote " + target + " (" + generated.id() + "@" + connectorVersion + ", " + count
                    + " operation" + (count == 1 ? "" : "s") + ").");
            generated.notes().forEach(note -> getLog().warn(note));
        } catch (GenerationException e) {
            throw new MojoFailureException(e.getMessage(), e);
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
