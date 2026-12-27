package io.mateu.workflow.codegen;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Compiles the worker a generated project carries, and runs it against an engine. */
class GeneratedHttpWorkerTest {

    @TempDir
    Path classes;

    private Class<?> compile() throws Exception {
        var units = new ArrayList<JavaFileObject>();
        for (var name : List.of("EventConductorHttpWorker", "TaskFailure")) {
            try (var in = getClass().getResourceAsStream("/templates/workers/java/" + name + ".java")) {
                units.add(new GeneratedSourcesCompileTest.StringSource("com.acme." + name,
                        new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("__PACKAGE__", "com.acme")));
            }
        }
        assertThat(ToolProvider.getSystemJavaCompiler().getTask(null, null, null, List.of("-d", classes.toString(),
                "-classpath", System.getProperty("java.class.path")), null, units).call()).isTrue();
        return new URLClassLoader(new URL[] {classes.toUri().toURL()}, getClass().getClassLoader())
                .loadClass("com.acme.EventConductorHttpWorker");
    }

    @Test
    void anActivationWhoseAnswerStallsHalfwayIsGivenUpAndTheWorkerAsksAgain() throws Exception {
        var asked = new AtomicInteger();
        var again = new CountDownLatch(1);
        var end = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/workflow/api/workers/activate", exchange -> {
            var body = "{\"tasks\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            if (asked.incrementAndGet() == 1) {
                exchange.getResponseBody().write(body, 0, 5);
                exchange.getResponseBody().flush();
            } else {
                again.countDown();
            }
            try {
                end.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });
        server.start();
        var type = compile();
        var function = type.getClassLoader().loadClass("com.acme.EventConductorHttpWorker$TaskFunction");
        // The worker waits waitMs plus 15 s for an activation: this makes it one second.
        var worker = (AutoCloseable) type.getConstructor(String.class, String.class, String.class, String.class, int.class,
                long.class, long.class, function).newInstance("http://127.0.0.1:" + server.getAddress().getPort(), null, "w",
                "t", 1, 60_000L, -14_000L, Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {function},
                        (proxy, method, args) -> null));
        type.getMethod("start").invoke(worker);
        try {
            assertThat(again.await(15, TimeUnit.SECONDS)).isTrue();
        } finally {
            end.countDown();
            worker.close();
            server.stop(0);
        }
    }
}
