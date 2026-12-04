package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** A row of the AI usage ledger (see {@code AiUsageRecord}); indexes repeated from V63 for ddl-auto schemas. */
@Entity
@Table(name = "ai_usage_record", indexes = {
        @Index(name = "idx_ai_usage_process", columnList = "processId"),
        @Index(name = "idx_ai_usage_definition_time", columnList = "workflowDefinitionId, recordedAt")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class AiUsageRecordEntity {
    @Id
    private String id;
    private String processId;
    private String workflowDefinitionId;
    private String stepExecutionId;
    private String stepId;
    private String stepType;
    private int attempt;
    private String outcome;
    private String provider;
    private String model;
    private Long inputTokens;
    private Long outputTokens;
    private Long totalTokens;
    private Long cachedInputTokens;
    @Column(precision = 19, scale = 8)
    private BigDecimal cost;
    private String currency;
    private String costSource;
    private LocalDateTime recordedAt;
}
