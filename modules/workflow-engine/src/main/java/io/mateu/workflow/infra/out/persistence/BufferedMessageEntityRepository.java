package io.mateu.workflow.infra.out.persistence;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDateTime;
import java.util.List;

public interface BufferedMessageEntityRepository extends JpaRepository<BufferedMessageEntity, String> {

    @Query("select m from BufferedMessageEntity m where m.subscriptionKey = :subscriptionKey"
            + " and m.receivedAt >= :receivedAfter and m.expiresAt > :now order by m.receivedAt desc, m.id desc")
    List<BufferedMessageEntity> findTakeable(String subscriptionKey, LocalDateTime receivedAfter, LocalDateTime now,
                                             Pageable pageable);

    /** The ones that follow {@code (lastReceivedAt, lastId)} in that order, whatever was deleted meanwhile. */
    @Query("select m from BufferedMessageEntity m where m.subscriptionKey = :subscriptionKey"
            + " and m.receivedAt >= :receivedAfter and m.expiresAt > :now"
            + " and (m.receivedAt < :lastReceivedAt or (m.receivedAt = :lastReceivedAt and m.id < :lastId))"
            + " order by m.receivedAt desc, m.id desc")
    List<BufferedMessageEntity> findTakeableAfter(String subscriptionKey, LocalDateTime receivedAfter, LocalDateTime now,
                                                  LocalDateTime lastReceivedAt, String lastId, Pageable pageable);

    List<BufferedMessageEntity> findAllByOrderByReceivedAtDesc(Pageable pageable);

    List<BufferedMessageEntity> findByMessageNameOrderByReceivedAtDesc(String messageName, Pageable pageable);

    /** The claim: whoever deletes the row took the message. */
    @Modifying
    @Query("delete from BufferedMessageEntity m where m.id = :id")
    int deleteOne(String id);

    @Modifying
    @Query("delete from BufferedMessageEntity m where m.expiresAt <= :now")
    int deleteExpired(LocalDateTime now);
}
