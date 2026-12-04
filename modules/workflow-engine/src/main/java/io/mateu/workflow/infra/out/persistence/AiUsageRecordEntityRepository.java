package io.mateu.workflow.infra.out.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface AiUsageRecordEntityRepository extends JpaRepository<AiUsageRecordEntity, String> {

    List<AiUsageRecordEntity> findAllByProcessIdOrderByRecordedAtAsc(String processId);

    String SUMMARY_SELECT = """
            select r.workflowDefinitionId as workflowDefinitionId, r.model as model, r.currency as currency,
                   count(r) as calls, coalesce(sum(r.inputTokens), 0) as inputTokens,
                   coalesce(sum(r.outputTokens), 0) as outputTokens, coalesce(sum(r.totalTokens), 0) as totalTokens,
                   sum(r.cost) as cost
            from AiUsageRecordEntity r
            """;
    String SUMMARY_GROUP = " group by r.workflowDefinitionId, r.model, r.currency"
            + " order by r.workflowDefinitionId, r.model, r.currency";

    /** Unset bounds are passed as far-away dates by the caller, so no parameter is ever bound as an untyped null. */
    @Query(SUMMARY_SELECT + " where r.recordedAt >= :fromTime and r.recordedAt < :toTime" + SUMMARY_GROUP)
    List<SummaryView> summarize(@Param("fromTime") LocalDateTime from, @Param("toTime") LocalDateTime to);

    @Query(SUMMARY_SELECT + " where r.workflowDefinitionId = :definition"
            + " and r.recordedAt >= :fromTime and r.recordedAt < :toTime" + SUMMARY_GROUP)
    List<SummaryView> summarizeDefinition(@Param("definition") String definition,
                                          @Param("fromTime") LocalDateTime from, @Param("toTime") LocalDateTime to);

    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("delete from AiUsageRecordEntity r where r.processId in :processIds")
    int deleteByProcessIdIn(@Param("processIds") Collection<String> processIds);

    interface SummaryView {
        String getWorkflowDefinitionId();

        String getModel();

        String getCurrency();

        Long getCalls();

        Long getInputTokens();

        Long getOutputTokens();

        Long getTotalTokens();

        BigDecimal getCost();
    }
}
