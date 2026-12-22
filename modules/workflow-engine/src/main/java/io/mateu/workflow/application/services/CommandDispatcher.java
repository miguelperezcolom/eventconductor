package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.CommandPublisher;
import io.mateu.workflow.application.out.ConcurrentProcessAccessException;
import io.mateu.workflow.application.out.UpstreamEventPublisher;
import io.mateu.workflow.ddd.DomainEvent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The one place a targeted operator command (retry / restart / pause / resume a process by id) is
 * routed. Sharded ({@code workflow.sharding.enabled=true}) → the {@link CommandPublisher}, which sends
 * it to the shard that owns the process. Single cluster (default) → this shard's own {@code upstream},
 * exactly as before, where Kafka partitioning already delivers it to the owning pod.
 *
 * <p>So the control-plane entry points (the MCP tools, the UI actions) call {@code dispatch(command)}
 * and stay ignorant of sharding.
 */
@Component
public class CommandDispatcher {

    static final int MAX_ATTEMPTS = 4;
    private static final long BACKOFF_MS = 25;

    private final UpstreamEventPublisher upstreamEventPublisher;
    private final CommandPublisher commandPublisher;
    private final boolean sharding;

    public CommandDispatcher(UpstreamEventPublisher upstreamEventPublisher,
                             CommandPublisher commandPublisher,
                             @Value("${workflow.sharding.enabled:false}") boolean sharding) {
        this.upstreamEventPublisher = upstreamEventPublisher;
        this.commandPublisher = commandPublisher;
        this.sharding = sharding;
    }

    public void dispatch(DomainEvent command) {
        if (sharding) {
            commandPublisher.publish(command);
        } else {
            publishWhenFree(command);
        }
    }

    /**
     * Embedded mode runs the command on the caller's thread, where nothing redelivers it: an operator who acted
     * while the engine was moving the same process got the lost race as an error. Kafka mode redelivers it, so
     * here it is tried again. Safe, because a refused command left nothing behind (its transaction rolled back
     * whole), but not inside a caller's transaction, which the refusal may have taken with it.
     */
    private void publishWhenFree(DomainEvent command) {
        for (int attempt = 1; ; attempt++) {
            try {
                upstreamEventPublisher.publish(command);
                return;
            } catch (ConcurrentProcessAccessException busy) {
                if (attempt >= MAX_ATTEMPTS || TransactionSynchronizationManager.isActualTransactionActive()) {
                    throw busy;
                }
                try {
                    Thread.sleep(BACKOFF_MS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw busy;
                }
            }
        }
    }
}
