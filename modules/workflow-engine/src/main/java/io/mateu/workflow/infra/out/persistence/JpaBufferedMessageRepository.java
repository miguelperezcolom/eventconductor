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
import java.util.function.Predicate;

/** Buffered messages in the database, shared by every pod of the engine. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
public class JpaBufferedMessageRepository implements BufferedMessageRepository {

    /** How many candidates one take reads at a time. */
    private static final int CANDIDATES = 8;

    final BufferedMessageEntityRepository repository;
    final io.mateu.workflow.application.out.CommittedView committedView;

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void save(BufferedMessage message) {
        repository.saveAndFlush(new BufferedMessageEntity(message.id(), message.subscriptionKey(),
                JpaEventReceiptRepository.cut(message.messageName(), 255),
                JpaEventReceiptRepository.cut(message.correlationKey(), 1024), message.payload(),
                utc(message.receivedAt()), utc(message.expiresAt())));
    }

    /**
     * Read as committed now: where a transaction sees the database as it was when it began (REPEATABLE READ,
     * MariaDB's default), the caller's may have begun before the message was kept.
     */
    @Override
    public Optional<BufferedMessage> find(String takerId, String subscriptionKey, Instant receivedAfter, Instant now,
                                          Predicate<BufferedMessage> mayTake) {
        return committedView.call(() -> findCommitted(subscriptionKey, receivedAfter, now, mayTake));
    }

    private Optional<BufferedMessage> findCommitted(String subscriptionKey, Instant receivedAfter, Instant now,
                                                    Predicate<BufferedMessage> mayTake) {
        // Newest first, a page at a time: the rows this taker may not have stay where they are, however many there
        // are before one it may. Each page starts after the last row read, not at an offset, which other takers'
        // deletes would move.
        var rows = repository.findTakeable(subscriptionKey, utc(receivedAfter), utc(now), PageRequest.of(0, CANDIDATES));
        while (true) {
            for (var row : rows) {
                var message = toMessage(row);
                if (mayTake.test(message)) {
                    return Optional.of(message);
                }
            }
            if (rows.size() < CANDIDATES) {
                return Optional.empty();
            }
            var last = rows.getLast();
            rows = repository.findTakeableAfter(subscriptionKey, utc(receivedAfter), utc(now), last.getReceivedAt(),
                    last.getId(), PageRequest.of(0, CANDIDATES));
        }
    }

    /**
     * The delete is the claim, in the transaction that completes the step: they are committed together or not at all.
     * A second taker waits for that commit, and then finds nothing to delete.
     */
    @Override
    @Transactional
    public boolean claim(BufferedMessage message, String takerId) {
        return repository.deleteOne(message.id()) == 1;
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
