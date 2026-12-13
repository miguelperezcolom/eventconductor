package io.mateu.workflow.worker.remote;

import org.springframework.context.SmartLifecycle;

/**
 * Starts the {@link RemoteWorker} once the application context is ready and stops it gracefully on
 * shutdown — before the beans its handlers use are destroyed, since a lifecycle bean is stopped first.
 */
public class RemoteWorkerLifecycle implements SmartLifecycle {

    private final RemoteWorker worker;
    private final boolean autoStartup;

    public RemoteWorkerLifecycle(RemoteWorker worker, boolean autoStartup) {
        this.worker = worker;
        this.autoStartup = autoStartup;
    }

    @Override
    public void start() {
        worker.start();
    }

    @Override
    public void stop() {
        worker.stop();
    }

    @Override
    public boolean isRunning() {
        return worker.isRunning();
    }

    @Override
    public boolean isAutoStartup() {
        return autoStartup;
    }

    public RemoteWorker worker() {
        return worker;
    }
}
