#set( $d = '$' )
package ${package};

import io.mateu.workflow.worker.remote.RemoteWorkers;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The worker, with no framework: reads application.properties, asks the engine for the tasks of its topics
 * and runs them with the handlers in {@link Tasks}, until the process is stopped.
 */
public class Worker {

    public static void main(String[] args) throws IOException {
        var worker = RemoteWorkers.builder()
                .config(configuration())
                .registrations(Tasks.all())
                .build();
        Runtime.getRuntime().addShutdownHook(new Thread(worker::stop, "worker-shutdown"));
        worker.start();   // its polling thread keeps the JVM running
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("[$]\\{([^}:]+)(?::([^}]*))?}");

    /**
     * application.properties, with each ${d}{NAME:default} taken from the environment variable NAME (or the
     * default); a -Dkey=value system property overrides a key.
     */
    static Map<String, String> configuration() throws IOException {
        var file = new Properties();
        try (InputStream in = Worker.class.getResourceAsStream("/application.properties")) {
            if (in != null) {
                file.load(in);
            }
        }
        var config = new LinkedHashMap<String, String>();
        for (var key : file.stringPropertyNames()) {
            config.put(key, resolve(System.getProperty(key, file.getProperty(key))));
        }
        return config;
    }

    static String resolve(String value) {
        Matcher m = PLACEHOLDER.matcher(value);
        var out = new StringBuilder();
        while (m.find()) {
            var env = System.getenv(m.group(1));
            var replacement = env != null ? env : m.group(2) != null ? m.group(2) : "";
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        return m.appendTail(out).toString();
    }
}
