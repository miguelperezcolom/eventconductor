package io.mateu.workflow.kafka;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.stream.binding.BindingService;
import org.springframework.cloud.stream.binding.InputBindingLifecycle;

import java.time.Duration;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Binds the consumers without holding the application's start for a broker that does not answer.
 *
 * <p>Spring Cloud Stream binds them one after another on the main thread, before the web server starts. With the
 * broker down each one waits for its admin client to give up ({@code default.api.timeout.ms}, 15 s in the standalone
 * applications) and only then goes to the background retry. The orchestrator binds five: it answered nothing, health
 * included, for more than a minute.
 *
 * <p>Here they are bound on a thread of their own and the start waits for it only so long. With the broker up nothing
 * changes: the consumers are bound before the web server starts, and a binding that is misconfigured still fails the
 * start. With the broker down the application starts without its consumers, and they are bound when the broker is back.
 */
class BackgroundInputBindings extends InputBindingLifecycle {

    private static final Logger log = LoggerFactory.getLogger(BackgroundInputBindings.class);

    private static final Duration STOP_TIMEOUT = Duration.ofSeconds(10);

    private final Duration startupWait;
    private final Duration retryInterval;

    private volatile Attempt attempt;

    BackgroundInputBindings(BindingService bindingService, Duration startupWait, Duration retryInterval) {
        // The start itself collects the bindables from the context.
        super(bindingService, new HashMap<>());
        this.startupWait = startupWait;
        this.retryInterval = retryInterval;
    }

    @Override
    public synchronized void start() {
        if (attempt != null) {
            return;
        }
        var current = new Attempt();
        attempt = current;
        current.thread.start();
        try {
            current.awaitFirst();
        } catch (RuntimeException | Error e) {
            attempt = null;
            throw e;
        }
    }

    @Override
    public synchronized void stop() {
        var current = attempt;
        if (current == null) {
            return;
        }
        attempt = null;
        current.cancel();
    }

    /** From the moment the start is asked for: a context that closes meanwhile has to stop this too. */
    @Override
    public boolean isRunning() {
        return attempt != null;
    }

    private void bind() {
        super.start();
    }

    private void unbind() {
        super.stop();
    }

    private final class Attempt {

        private final CompletableFuture<Void> first = new CompletableFuture<>();
        private final Thread thread = new Thread(this::run, "eventconductor-bindings");
        private volatile boolean cancelled;

        Attempt() {
            thread.setDaemon(true);
        }

        private void run() {
            while (!cancelled) {
                try {
                    bind();
                    if (!first.complete(null) && !cancelled) {
                        log.info("The Kafka consumers' bindings are set up; one whose broker did not answer is "
                                + "retried until it does.");
                    }
                    break;
                } catch (RuntimeException | Error e) {
                    // The start is still waiting: it fails with this, as it would without the thread.
                    if (first.completeExceptionally(e)) {
                        return;
                    }
                    if (!cancelled) {
                        log.error("Could not bind the Kafka consumers; retrying in {} s", retryInterval.toSeconds(), e);
                        pause();
                    }
                }
            }
            if (cancelled) {
                unbind();
            }
        }

        private void pause() {
            try {
                Thread.sleep(retryInterval);
            } catch (InterruptedException e) {
                // Only cancel() interrupts, and the loop looks at that.
            }
        }

        void awaitFirst() {
            try {
                first.get(startupWait.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                // Whoever completes it first decides: from here on a failure is the thread's to retry.
                if (first.complete(null)) {
                    log.warn("The Kafka broker has not answered in {} s: starting without the consumers, which are "
                            + "bound in the background as soon as it does.", startupWait.toSeconds());
                } else {
                    rethrow();
                }
            } catch (ExecutionException e) {
                rethrow();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                first.complete(null);
            }
        }

        private void rethrow() {
            if (first.isCompletedExceptionally()) {
                switch (first.exceptionNow()) {
                    case RuntimeException e -> throw e;
                    case Error e -> throw e;
                    case Throwable e -> throw new IllegalStateException(e);
                }
            }
        }

        /**
         * Each binding still waiting for the broker needs its own interruption. Past the limit the thread is left to
         * finish: it unbinds whatever it bound.
         */
        void cancel() {
            cancelled = true;
            var deadline = System.nanoTime() + STOP_TIMEOUT.toNanos();
            try {
                while (thread.isAlive() && System.nanoTime() < deadline) {
                    thread.interrupt();
                    thread.join(200);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!thread.isAlive()) {
                unbind();
            }
        }
    }
}
