package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.application.out.BufferedMessageRepository;
import io.mateu.workflow.domain.aggregates.BufferedMessage;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** Buffered messages in the database, shared by every pod of the engine. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
public class JpaBufferedMessageRepository implements BufferedMessageRepository {

    /** How many candidates one take looks at before giving up on a burst of concurrent takers. */
    private static final int CANDIDATES = 8;

    final BufferedMessageEntityRepository repository;

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void save(BufferedMessage message) {
        repository.saveAndFlush(new BufferedMessageEntity(message.id(), message.subscriptionKey(),
                JpaEventReceiptRepository.cut(message.messageName(), 255),
                JpaEventReceiptRepository.cut(message.correlationKey(), 1024), message.payload(),
                utc(message.receivedAt()), utc(message.expiresAt())));
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<BufferedMessage> take(String subscriptionKey, Instant receivedAfter, Instant now) {
        // Newest first; the delete is the claim, so of two pods taking at once exactly one gets each row and
        // the other moves on to the next candidate (or finds none).
        for (var row : repository.findTakeable(subscriptionKey, utc(receivedAfter), utc(now),
                PageRequest.of(0, CANDIDATES))) {
            if (repository.deleteOne(row.getId()) == 1) {
                return Optional.of(toMessage(row));
            }
        }
        return Optional.empty();
    }

    @Override
    @Transactional(readOnly = true)
    public List<BufferedMessage> recent(int limit, String messageName) {
        var page = PageRequest.of(0, Math.max(1, limit));
        var rows = messageName == null ? repository.findAllByOrderByReceivedAtDesc(page)
                : repository.findByMessageNameOrderByReceivedAtDesc(messageName, page);
        return rows.stream().map(JpaBufferedMessageRepository::toMessage).toList();
    }

    @Override
    @Transactional
    public int purgeExpired(Instant now) {
        return repository.deleteExpired(utc(now));
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static BufferedMessage toMessage(BufferedMessageEntity row) {
        return new BufferedMessage(row.getId(), row.getSubscriptionKey(), row.getMessageName(), row.getCorrelationKey(),
                row.getPayload(), row.getReceivedAt().toInstant(ZoneOffset.UTC), row.getExpiresAt().toInstant(ZoneOffset.UTC));
    }
}
