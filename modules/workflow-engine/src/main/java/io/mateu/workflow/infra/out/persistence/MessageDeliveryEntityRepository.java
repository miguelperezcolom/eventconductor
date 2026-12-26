package io.mateu.workflow.infra.out.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDateTime;

public interface MessageDeliveryEntityRepository extends JpaRepository<MessageDeliveryEntity, String> {

    @Modifying
    @Query("delete from MessageDeliveryEntity d where d.takenAt < :cutoff")
    int deleteTakenBefore(LocalDateTime cutoff);
}
