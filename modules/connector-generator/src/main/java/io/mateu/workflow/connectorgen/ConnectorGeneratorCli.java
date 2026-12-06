package io.mateu.workflow.connectorgen;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The command line:
 * <pre>
 * java -jar connector-generator-&lt;version&gt;-cli.jar --spec openapi.yaml --id stripe \
 *      --operations createCustomer,createPaymentIntent
 * </pre>
 * Writes {@code <id>.ecconnector} (or {@code --out}) and prints what it left out. {@code connector import} may
 * precede the options ({@code ... connector import --spec ...}), as in the integrations plan.
 */
public final class ConnectorGeneratorCli {

    static final String USAGE = """
            Generates an EventConductor connector (.ecconnector) from an OpenAPI 3.x document.

            Usage: java -jar connector-generator-cli.jar [connector import] --spec <file|https-url> [options]

              --spec <file|url>         the OpenAPI document, JSON or YAML (required)
              --id <id>                 the connector id (default: from the document's title)
              --version <n>             the connector version (default: 1)
              --title <text>            the connector title (default: the document's)
              --base-url <url>          the API's base URL (default: the document's first server)
              --operations <a,b>        only these operations (operationIds or generated names)
              --tags <a,b>              only operations with one of these tags
              --paths <glob,glob>       only operations under these paths (* matches anything: /v1/customers*)
              --include-deprecated      keep deprecated operations
              --max-outputs <n>         outputs per operation, at most (default: 12)
              --out <file>              where to write (default: <id>.ecconnector in the current directory)
              --stdout                  print the connector instead of writing a file
              --force                   overwrite an existing file
              --allow-http              fetch a plain-http URL
              --allow-internal-hosts    fetch from a host on a loopback/private/link-local address
              --help                    this text
            """;

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err, Path.of("")));
    }

    /** Runs the command; returns the exit code (0 written, 1 failed, 2 bad usage). */
    static int run(String[] args, PrintStream out, PrintStream err, Path workingDirectory) {
        var arguments = new ArrayList<>(Arrays.asList(args));
        if (arguments.size() >= 2 && arguments.get(0).equals("connector") && arguments.get(1).equals("import")) {
            arguments.subList(0, 2).clear();
        } else if (!arguments.isEmpty() && arguments.getFirst().equals("import")) {
            arguments.removeFirst();
        }
        String spec = null;
        String outFile = null;
        boolean toStdout = false;
        boolean force = false;
        boolean allowHttp = false;
        boolean allowInternal = false;
        var options = GenerationOptions.defaults();
        try {
            for (int i = 0; i < arguments.size(); i++) {
                var arg = arguments.get(i);
                switch (arg) {
                    case "--help", "-h" -> {
                        out.print(USAGE);
                        return 0;
                    }
                    case "--spec" -> spec = value(arguments, ++i, arg);
                    case "--id" -> options = options.withId(value(arguments, ++i, arg));
                    case "--version" -> options = options.withVersion(number(value(arguments, ++i, arg), arg));
                    case "--title" -> options = options.withTitle(value(arguments, ++i, arg));
                    case "--base-url" -> options = options.withBaseUrl(value(arguments, ++i, arg));
                    case "--operations" -> options = options.withOperations(set(value(arguments, ++i, arg)));
                    case "--tags" -> options = options.withTags(set(value(arguments, ++i, arg)));
                    case "--paths" -> options = options.withPaths(List.copyOf(set(value(arguments, ++i, arg))));
                    case "--include-deprecated" -> options = options.withIncludeDeprecated(true);
                    case "--max-outputs" -> options = options.withMaxOutputs(number(value(arguments, ++i, arg), arg));
                    case "--out" -> outFile = value(arguments, ++i, arg);
                    case "--stdout" -> toStdout = true;
                    case "--force" -> force = true;
                    case "--allow-http" -> allowHttp = true;
                    case "--allow-internal-hosts" -> allowInternal = true;
                    default -> throw new IllegalArgumentException("Unknown option " + arg + ".");
                }
            }
            if (spec == null) {
                throw new IllegalArgumentException("--spec is required.");
            }
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println();
            err.print(USAGE);
            return 2;
        }
        try {
            var loaded = new SpecLoader(new SpecLoader.FetchPolicy(allowHttp, allowInternal)).load(spec);
            var generated = OpenApiConnectorGenerator.generate(loaded, options);
            if (toStdout) {
                out.print(generated.text());
            } else {
                var target = workingDirectory.resolve(outFile != null ? outFile : generated.fileName());
                write(target, generated.text(), force);
                out.println("Wrote " + target + " (" + generated.id() + "@" + options.version() + ", "
                        + ((java.util.Map<?, ?>) generated.document().get("operations")).size() + " operations).");
            }
            generated.notes().forEach(note -> err.println("note: " + note));
            return 0;
        } catch (GenerationException e) {
            err.println(e.getMessage());
            return 1;
        }
    }

    /** Writes the file; an existing one is the author's edits, so it is only replaced with {@code force}. */
    public static void write(Path target, String text, boolean force) {
        if (Files.exists(target) && !force) {
            throw new GenerationException(target + " exists: it may hold your edits. Write elsewhere, or overwrite it"
                    + " on purpose (force).");
        }
        try {
            if (target.toAbsolutePath().getParent() != null) {
                Files.createDirectories(target.toAbsolutePath().getParent());
            }
            Files.writeString(target, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new GenerationException("Could not write " + target + ": " + e.getMessage(), e);
        }
    }

    /** {@code a, b,,c} → {@code [a, b, c]}. */
    public static Set<String> set(String commaSeparated) {
        var values = new LinkedHashSet<String>();
        if (commaSeparated != null) {
            for (var value : commaSeparated.split(",")) {
                if (!value.isBlank()) {
                    values.add(value.trim());
                }
            }
        }
        return values;
    }

    private static String value(List<String> arguments, int index, String option) {
        if (index >= arguments.size() || arguments.get(index).startsWith("--")) {
            throw new IllegalArgumentException(option + " needs a value.");
        }
        return arguments.get(index);
    }

    private static int number(String value, String option) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(option + " takes a whole number (was '" + value + "').");
        }
    }

    private ConnectorGeneratorCli() {
    }
}
