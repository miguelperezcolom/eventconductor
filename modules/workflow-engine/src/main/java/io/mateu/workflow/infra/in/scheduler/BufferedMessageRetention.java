package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.application.services.MessageBuffer;
import io.mateu.workflow.time.EngineClock;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Forgets the buffered messages nobody took before they expired (a WAIT_FOR_MESSAGE {@code buffer}), every
 * {@code workflow.messages.buffer.purge-interval} (a minute by default). An expired one is never handed to a step
 * anyway — this only keeps the store small. Every pod may run it: the delete is idempotent and indexed.
 */
@Component
@Slf4j
public class BufferedMessageRetention implements SchedulerPass {

    final MessageBuffer buffer;
    final Duration interval;
    final boolean background;

    private ScheduledExecutorService purger;

    public BufferedMessageRetention(MessageBuffer buffer,
                                    @Value("${workflow.messages.buffer.purge-interval:PT1M}") Duration interval,
                                    @Value("${" + BACKGROUND_PROPERTY + ":true}") boolean background) {
        this.buffer = buffer;
        this.interval = interval;
        this.background = background;
    }

    @PostConstruct
    void start() {
        var millis = interval.toMillis();
        if (millis <= 0 || !background) {
            return;
        }
        purger = Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "buffered-message-retention");
            thread.setDaemon(true);
            return thread;
        });
        purger.scheduleWithFixedDelay(this::purgeQuietly, millis, millis, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (purger != null) {
            purger.shutdownNow();
        }
    }

    /** Which deliveries were taken (see MessageDeliveryRepository); absent in hand-built instances. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.out.MessageDeliveryRepository deliveries;

    /** How long a message delivered again is still recognised. */
    @Value("${workflow.messages.delivery-retention:P1D}")
    Duration deliveryRetention = Duration.ofDays(1);

    /** One pass: forgets the buffered messages past their expiry, and the deliveries past their retention. */
    @Override
    public int runOnce() {
        if (deliveries != null) {
            deliveries.purgeTakenBefore(EngineClock.instant().minus(deliveryRetention));
        }
        var purged = buffer.purgeExpired(EngineClock.instant());
        if (purged > 0) {
            log.info("Forgot {} buffered messages nobody took before they expired", purged);
        }
        return purged;
    }

    void purgeQuietly() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("Could not purge buffered messages; will retry", e);
        }
    }
}
