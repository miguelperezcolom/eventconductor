package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * What the cron scan remembers about one schedule between scans and across restarts: the occurrence it fired
 * last and the business key of the process it started last. Declared here as well as in
 * {@code V70__cron_state_and_schedule_policies.sql}, for the schemas {@code ddl-auto} creates.
 */
@Entity
@Table(name = "cron_state")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class CronStateEntity {

    /** SHA-256 of the tracking key: a tracking key can be longer than a key may be. */
    @Id
    @Column(name = "state_key", length = 64)
    private String stateKey;

    @Column(name = "tracking_key", length = 1024, nullable = false)
    private String trackingKey;

    /** The occurrence fired last, as ISO text with its zone ({@code ZonedDateTime.toString()}). */
    @Column(name = "last_fire", length = 64, nullable = false)
    private String lastFire;

    @Column(name = "last_business_key", length = 1024)
    private String lastBusinessKey;

    /** When the process of {@link #lastBusinessKey} was asked for; with none yet, when the row was written. */
    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
