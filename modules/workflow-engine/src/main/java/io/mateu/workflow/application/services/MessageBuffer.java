package io.mateu.workflow.application.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.out.BufferedMessageRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.usecases.correlatemessage.CorrelateMessageCommand;
import io.mateu.workflow.domain.aggregates.BufferedMessage;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.EmbeddedProcessDefinitions;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.time.EngineClock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Messages that arrive before the {@code WAIT_FOR_MESSAGE} step that wants them is waiting (see
 * {@link Step#buffer()}).
 *
 * <ul>
 *   <li><b>Which messages are kept</b>: a message that matched no waiting step, when some deployed definition has a
 *       WAIT_FOR_MESSAGE on its name with a {@code buffer} — for the longest buffer declared for that name. Read
 *       from the definitions and cached for a few seconds, since every unmatched message asks.</li>
 *   <li><b>Who takes one</b>: a step with a buffer, when it starts waiting (or its correlation key moves), takes
 *       the newest message kept for its name and key that arrived within its own buffer. Taking removes it, so a
 *       message completes one wait, as it would have had that step been waiting when it arrived.</li>
 * </ul>
 *
 * <p>The payload is stored with sensitive variables sealed, by every definition's policy (a message correlates to
 * processes not known yet).
 */
@Service
public class MessageBuffer {

    private static final long TTL_CACHE_NANOS = 5_000_000_000L;
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Cached(Map<String, Duration> ttls, long at) {
    }

    private final BufferedMessageRepository repository;
    private final ObjectProvider<WorkflowDefinitionRepository> definitions;
    private final ObjectProvider<VariableProtection> protection;
    private volatile Cached cached;

    public MessageBuffer(BufferedMessageRepository repository, ObjectProvider<WorkflowDefinitionRepository> definitions,
                         ObjectProvider<VariableProtection> protection) {
        this.repository = repository;
        this.definitions = definitions;
        this.protection = protection;
    }

    /** How long an unmatched message of this name is kept: the longest buffer declared for it, or null for none. */
    public Duration ttlFor(String messageName) {
        if (messageName == null) {
            return null;
        }
        var current = cached;
        if (current == null || System.nanoTime() - current.at() > TTL_CACHE_NANOS) {
            var repository = definitions.getIfAvailable();
            current = new Cached(repository == null ? Map.of() : ttls(EmbeddedProcessDefinitions.withEmbedded(
                    repository.findAll())), System.nanoTime());
            cached = current;
        }
        return current.ttls().get(messageName);
    }

    /** Forgets what the definitions declared, so the next message reads them again (after an import). */
    public void definitionsChanged() {
        cached = null;
    }

    /** The longest buffer declared per message name across these definitions. */
    static Map<String, Duration> ttls(Collection<WorkflowDefinition> definitions) {
        var result = new HashMap<String, Duration>();
        for (var definition : definitions) {
            if (definition.steps() == null) {
                continue;
            }
            for (var step : definition.steps()) {
                var ttl = step.bufferTtl();
                if (ttl != null && StepType.WAIT_FOR_MESSAGE.equals(step.type()) && step.messageName() != null) {
                    result.merge(step.messageName(), ttl, (a, b) -> a.compareTo(b) >= 0 ? a : b);
                }
            }
        }
        return Map.copyOf(result);
    }

    /** Keeps a message nobody was waiting for, for {@code ttl}. */
    public BufferedMessage keep(CorrelateMessageCommand message, Duration ttl) {
        var now = EngineClock.instant();
        var kept = new BufferedMessage(UUID.randomUUID().toString(),
                BufferedMessage.subscriptionKey(message.messageName(), message.correlationKey()),
                message.messageName(), message.correlationKey(), payload(message), now, now.plus(ttl));
        repository.save(kept);
        return kept;
    }

    /** Takes the newest message kept for this name and key that arrived within {@code ttl}; it is gone from the store. */
    public Optional<Taken> take(String messageName, String correlationKey, Duration ttl) {
        return take(messageName, correlationKey, ttl, message -> true);
    }

    /**
     * As {@link #take(String, String, Duration)}, of the messages {@code mayTake} accepts: the newest one is gone from the store. The ones refused stay.
     */
    public Optional<Taken> take(String messageName, String correlationKey, Duration ttl,
                                Predicate<CorrelateMessageCommand> mayTake) {
        var now = EngineClock.instant();
        return repository.take(BufferedMessage.subscriptionKey(messageName, correlationKey), now.minus(ttl), now,
                        message -> mayTake.test(read(message)))
                .map(message -> new Taken(message, read(message)));
    }

    /** Puts back a message taken for a step that could not use it after all. */
    public void putBack(Taken taken) {
        repository.save(taken.stored());
    }

    /** The most recent messages kept, without their payload. */
    public List<BufferedMessage> recent(int limit, String messageName) {
        return repository.recent(limit, messageName).stream()
                .map(m -> new BufferedMessage(m.id(), m.subscriptionKey(), m.messageName(), m.correlationKey(), null,
                        m.receivedAt(), m.expiresAt()))
                .toList();
    }

    /** Forgets the messages past their expiry; how many. */
    public int purgeExpired(Instant now) {
        return repository.purgeExpired(now);
    }

    /** A message taken from the buffer: as stored, and read back as the command it arrived as. */
    public record Taken(BufferedMessage stored, CorrelateMessageCommand message) {
    }

    private String payload(CorrelateMessageCommand message) {
        var dto = new MessageReceived(message.messageName(), message.correlationKey(),
                message.variables() == null ? List.of() : message.variables().stream()
                        .map(v -> new io.mateu.workflow.dtos.Variable(v.name(), v.value())).toList(),
                message.origin(), message.sender());
        try {
            var json = JSON.writeValueAsString(dto);
            var protect = protection.getIfAvailable();
            return protect == null ? json : protect.sealPayload(json, protect.policies().global());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot keep message '" + message.messageName() + "'", e);
        }
    }

    private CorrelateMessageCommand read(BufferedMessage stored) {
        try {
            var protect = protection.getIfAvailable();
            var json = protect == null ? stored.payload() : protect.openPayload(stored.payload());
            var dto = JSON.readValue(json, MessageReceived.class);
            return new CorrelateMessageCommand(dto.messageName(), dto.correlationKey(),
                    dto.variables() == null ? List.of() : dto.variables().stream()
                            .map(v -> new Variable(v.name(), v.value())).toList(),
                    dto.origin(), dto.sender());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Cannot read buffered message " + stored.id(), e);
        }
    }
}
