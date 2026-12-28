package io.mateu.workflow.worker.kafka;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Bean;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** A worker to kill: {@code <name> <file it writes what it runs to> <properties…>}. */
public class WorkerInItsOwnProcess {

    record In(String id, Integer millis) {}

    record Out(String done) {}

    static String name;
    static Path runs;

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class App {
        @Bean
        TaskRegistration<In, Out> work() {
            TaskHandler<In, Out> handler = (in, context) -> {
                write("start " + in.id());
                Thread.sleep(in.millis());
                write("end " + in.id());
                return new Out(in.id());
            };
            return new TaskRegistration<>("work", 1, "downstream", In.class, Out.class, handler);
        }
    }

    static synchronized void write(String line) {
        try {
            Files.writeString(runs, name + " " + line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void main(String[] args) {
        name = args[0];
        runs = Path.of(args[1]);
        new SpringApplicationBuilder(App.class).web(WebApplicationType.NONE).run(Arrays.copyOfRange(args, 2, args.length));
        write("up");
    }
}
