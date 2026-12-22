package io.mateu.workflow.application.services;

import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.events.integration.ExternalEventRequested;
import io.mateu.workflow.time.EngineClock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.format.DateTimeFormatter;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;


/**
 * Tells the outside world that a process failed — or, if configured, that it ended in another way: a CloudEvent
 * on {@code workflow.events.lifecycle.destination} (one of {@code workflow.events.destinations}) when a process
 * reaches one of {@code workflow.events.lifecycle.statuses} (default ERROR and COMPENSATION_FAILED).
 *
 * <p>Emitted at the one chokepoint every status change goes through, the process's save ({@link
 * ProcessStatusAnnouncer}), onto the process's outbox: it is sent if, and only if, the transition commits, in
 * embedded mode to the application's publisher (and to this engine's own triggers), in kafka mode to the
 * destination's topic. Types: {@code <prefix>failed} (ERROR), {@code compensation-failed}, {@code compensated},
 * {@code completed}, {@code cancelled}, the prefix being {@code workflow.events.lifecycle.type-prefix}
 * ({@code io.eventconductor.process.}). The payload names the process, never its variables.
 */
@Component
@Slf4j
public class ProcessLifecycleEvents {

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final String destination;
    private final Set<ProcessStatus> statuses;
    private final String typePrefix;

    public ProcessLifecycleEvents(
            @Value("${workflow.events.lifecycle.destination:}") String destination,
            @Value("${workflow.events.lifecycle.statuses:ERROR,COMPENSATION_FAILED}") List<String> statuses,
            @Value("${workflow.events.lifecycle.type-prefix:io.eventconductor.process.}") String typePrefix) {
        this.destination = destination == null || destination.isBlank() ? null : destination.trim();
        this.statuses = parse(statuses);
        this.typePrefix = typePrefix == null ? "" : typePrefix.trim();
        if (this.destination != null) {
            log.info("Process lifecycle events: {} to destination '{}'", this.statuses, this.destination);
        }
    }

    /** Says so at startup when the destination is not configured: in kafka mode its events could not be sent. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void checkDestination(io.mateu.workflow.infra.config.EventDestinationsProperties destinations) {
        if (destination != null && destinations != null && !destinations.getDestinations().containsKey(destination)) {
            log.warn("workflow.events.lifecycle.destination '{}' is not one of workflow.events.destinations ({}):"
                    + " in kafka mode its events cannot be sent", destination, destinations.getDestinations().keySet());
        }
    }

    private static Set<ProcessStatus> parse(List<String> names) {
        var parsed = EnumSet.noneOf(ProcessStatus.class);
        for (var name : names == null ? List.<String>of() : names) {
            if (name == null || name.isBlank()) {
                continue;
            }
            try {
                var status = ProcessStatus.valueOf(name.trim().toUpperCase(Locale.ROOT));
                if (typeSuffix(status) == null) {
                    log.warn("workflow.events.lifecycle.statuses: {} is not an end a process reaches; ignored", name);
                } else {
                    parsed.add(status);
                }
            } catch (IllegalArgumentException e) {
                log.warn("workflow.events.lifecycle.statuses: unknown status '{}'; ignored", name);
            }
        }
        return parsed;
    }

    /** Whether any event is configured: a destination and at least one status. */
    public boolean isEnabled() {
        return destination != null && !statuses.isEmpty();
    }

    /** The type's last part for a status, or null for one that is not an end (RUNNING, PENDING, PAUSED). */
    static String typeSuffix(ProcessStatus status) {
        if (status == null) {
            return null;
        }
        return switch (status) {
            case ERROR -> "failed";
            case COMPENSATION_FAILED -> "compensation-failed";
            case COMPENSATED -> "compensated";
            case COMPLETED -> "completed";
            case CANCELLED -> "cancelled";
            default -> null;
        };
    }

    /** Queues the event on the process when this save moves it into a configured status. */
    public void emitIfChanged(Process process, ProcessStatus previousStatus) {
        var status = process.getStatus();
        if (!isEnabled() || status == previousStatus || status == null || !statuses.contains(status)) {
            return;
        }
        process.send(event(process, previousStatus));
    }

    private static String json(Object data) {
        try {
            return JSON.writeValueAsString(data);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    ExternalEventRequested event(Process process, ProcessStatus previousStatus) {
        var status = process.getStatus();
        var data = new LinkedHashMap<String, Object>();
        data.put("processId", process.getId());
        data.put("businessKey", process.getBusinessKey());
        data.put("name", process.getName());
        data.put("workflowDefinitionId", process.getWorkflowDefinitionId());
        data.put("workflowDefinitionVersion", process.getWorkflowDefinitionVersion());
        data.put("status", status.name());
        data.put("previousStatus", previousStatus == null ? null : previousStatus.name());
        data.put("parentStepExecutionId", process.getParentStepExecutionId());
        data.put("started", process.getStarted() == null ? null : process.getStarted().toString());
        data.put("finished", process.getFinished() == null ? null : process.getFinished().toString());
        var now = EngineClock.now().atZone(EngineClock.zone()).toOffsetDateTime();
        return new ExternalEventRequested(
                // One per transition — a process that fails, is retried and fails again sends two — and fixed once
                // queued: a redelivery from the outbox carries the same id, for consumers to deduplicate on.
                process.getId() + "-" + typeSuffix(status) + "-" + EngineClock.millis(),
                destination,
                typePrefix + typeSuffix(status),
                process.getId(),
                null,
                json(data),
                process.getId(),
                process.getWorkflowDefinitionId(),
                null,
                process.getBusinessKey(),
                now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
    }
}
