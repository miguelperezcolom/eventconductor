package io.mateu.workflow.infra.in.async.processupstreamevent;

import io.mateu.workflow.application.services.RefusedWorkerReply;
import io.mateu.workflow.application.services.UpstreamInputGuard;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.ddd.DomainEventHandler;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.input.InputLimits;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@Slf4j
public class ProcessUpstreamEventUseCase {

    final List<DomainEventHandler> handlers;
    final io.mateu.workflow.application.services.VariableProtection protection;

    public ProcessUpstreamEventUseCase(List<DomainEventHandler> handlers) {
        this(handlers, io.mateu.workflow.application.services.VariableProtection.none());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ProcessUpstreamEventUseCase(List<DomainEventHandler> handlers,
                                       io.mateu.workflow.application.services.VariableProtection protection) {
        this.handlers = handlers;
        this.protection = protection;
    }

    public void handle(ProcessUpstreamEventCommand command) {
        // Logged as it arrived (sealed values stay sealed, plain sensitive ones are masked), then opened:
        // every channel from outside converges here, so this is where sealed variables — from the broker,
        // an HTTP worker, a client that shares the keys — become the plaintext the domain works on.
        if (log.isInfoEnabled()) {
            log.info("Processing domain event: {}", abbreviated(protection.describe(command.event())));
        }
        DomainEvent event;
        try {
            event = protection.openEvent(command.event());
        } catch (io.mateu.workflow.crypto.UnknownEncryptionKeyException e) {
            // Refused as it came. The cause is not chained: it is not a stored row that waits for its key.
            throw doesNotOpen(e);
        } catch (io.mateu.workflow.crypto.VariableDecryptionException e) {
            // Altered, or never sealed at all: no key will ever open it, so sending the answer again is no way out.
            var refused = doesNotOpen(e);
            if (command.event() instanceof TaskStatusChanged reply && failed(reply, refused)) {
                return;
            }
            throw refused;
        }
        // Every channel from outside the engine converges here, so this is where "nothing enormous
        // gets in" is enforced — once, before any handler has allocated anything on the event's
        // behalf. A refusal is thrown for the same reason a handler failure is: what to do about it
        // depends on how the event arrived, and only the caller knows. See UpstreamInputGuard.
        try {
            UpstreamInputGuard.check(event);
        } catch (InputLimits.InputRejectedException refused) {
            // A worker's final answer is the one refusal that is not only the caller's business: the step it
            // answers would wait for ever for an answer that cannot be accepted (see RefusedWorkerReply).
            if (!(event instanceof TaskStatusChanged reply) || !failed(reply, refused)) {
                throw refused;
            }
            return;
        }
        dispatch(event);
    }

    private static InputLimits.InputRejectedException doesNotOpen(io.mateu.workflow.crypto.VariableDecryptionException e) {
        return new InputLimits.InputRejectedException("The event carries a value that does not open here: " + e.getMessage());
    }

    /** Fails the task of a refused final answer instead; false when that cannot be done either. */
    private boolean failed(TaskStatusChanged reply, InputLimits.InputRejectedException refused) {
        if (!RefusedWorkerReply.endsTheTask(reply)) {
            return false;
        }
        var failure = RefusedWorkerReply.failureOf(reply, refused.getMessage());
        try {
            failure.forEach(UpstreamInputGuard::check);
        } catch (InputLimits.InputRejectedException e) {
            return false; // it is the reply's identifiers that are refused: there is no task to fail
        }
        log.warn("A worker's answer for task {} was refused ({}); the task is failed with that reason",
                reply.taskExecutionId(), refused.getMessage());
        failure.forEach(this::dispatch);
        return true;
    }

    private void dispatch(DomainEvent event) {
        handlers.stream()
                .filter(h -> h.canHandle(event))
                // Failures are not caught here. Swallowing them was how an event the engine
                // could not process disappeared: logged once, never retried, never parked,
                // invisible to anyone not reading that log. Whoever delivered the event decides
                // what to do with the failure — retry it if the environment was at fault, park
                // it on the dead-letter destination if the event itself is defective — and that
                // decision cannot be made here, because it depends on how the event arrived.
                .forEach(h -> h.handle(event));
    }

    /** How much of an event one log line says: enough to tell which it is, whatever it carries. */
    public static final int LOGGED_EVENT_LENGTH = 4_000;

    /**
     * The event as logged. It is logged before its size is judged — the line is how an operator finds what
     * was then refused — so what it carries is not yet known to be small: a megabyte variable was a megabyte
     * log line, once per delivery of a message that is redelivered.
     */
    public static String abbreviated(Object described) {
        var text = String.valueOf(described);
        return text.length() <= LOGGED_EVENT_LENGTH ? text
                : text.substring(0, LOGGED_EVENT_LENGTH) + "… (" + text.length() + " characters)";
    }
}
