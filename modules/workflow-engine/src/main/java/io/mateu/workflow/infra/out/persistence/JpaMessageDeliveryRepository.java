package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.application.out.ConcurrentProcessAccessException;
import io.mateu.workflow.application.out.MessageDeliveryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

/** Message deliveries in the database, shared by every pod: the one that gets a partition finds what the last one did. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
public class JpaMessageDeliveryRepository implements MessageDeliveryRepository {

    final MessageDeliveryEntityRepository repository;

    @Override
    @Transactional(readOnly = true)
    public Optional<List<String>> takenBy(String deliveryKey) {
        return repository.findById(deliveryKey)
                .map(row -> row.getTakenBy() == null ? List.of() : List.of(row.getTakenBy().split(",")));
    }

    @Override
    @Transactional
    public void take(String deliveryKey, List<String> stepExecutionIds, Instant now) {
        try {
            repository.saveAndFlush(new MessageDeliveryEntity(deliveryKey, String.join(",", stepExecutionIds), utc(now)));
        } catch (DataIntegrityViolationException takenMeanwhile) {
            throw new ConcurrentProcessAccessException("of step executions " + stepExecutionIds, takenMeanwhile);
        }
    }

    @Override
    @Transactional
    public void forget(String deliveryKey) {
        repository.deleteById(deliveryKey);
    }

    @Override
    @Transactional
    public int purgeTakenBefore(Instant cutoff) {
        return repository.deleteTakenBefore(utc(cutoff));
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
