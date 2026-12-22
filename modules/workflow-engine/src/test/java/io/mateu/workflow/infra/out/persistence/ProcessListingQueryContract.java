package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The process listing's filtered query on a migrated database. The definition and status filters
 * used to read {@code (:ids is null or … in :ids)}, which renders as {@code (?, ?) is null} with two
 * or more ids — a tag matching several definitions — and is not portable SQL. They now take a flag.
 */
abstract class ProcessListingQueryContract {

    DataSource dataSource;
    AnnotationConfigApplicationContext context;
    JdbcTemplate jdbc;
    ProcessEntityRepository processes;

    abstract DataSource newMigratedDatabase();

    abstract void dispose(DataSource dataSource);

    @BeforeEach
    void openContext() {
        dataSource = newMigratedDatabase();
        context = AnalyticsJpaTestContext.open(dataSource);
        jdbc = context.getBean(JdbcTemplate.class);
        processes = context.getBean(ProcessEntityRepository.class);
        var created = LocalDateTime.of(2026, 1, 10, 9, 0);
        insert("p1", "order", "COMPLETED", created);
        insert("p2", "refund", "ERROR", created.plusMinutes(1));
        insert("p3", "invoice", "COMPLETED", created.plusMinutes(2));
        insert("p4", "order", "RUNNING", created.plusMinutes(3));
    }

    @AfterEach
    void closeContext() {
        if (context != null) {
            context.close();
        }
        if (dataSource != null) {
            dispose(dataSource);
        }
    }

    private void insert(String id, String definition, String status, LocalDateTime created) {
        jdbc.update("INSERT INTO process_entity (id, business_key, name, status, workflow_definition_id, created) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, "bk-" + id, "name-" + id, status, definition, Timestamp.valueOf(created));
    }

    private List<String> search(boolean anyDefinition, List<String> definitionIds, boolean anyStatus, List<String> statuses) {
        return processes.searchSummaries(false, null, null, null, anyDefinition, definitionIds, anyStatus, statuses,
                        null, null, PageRequest.of(0, 50)).stream()
                .map(ProcessEntityRepository.ProcessSummaryView::getId).sorted().toList();
    }

    @Test
    void severalDefinitionsAndSeveralStatusesFilterTogether() {
        assertThat(search(false, List.of("order", "refund"), false, List.of("COMPLETED", "ERROR")))
                .containsExactly("p1", "p2");
        assertThat(processes.countSummaries(false, null, null, null, false, List.of("order", "refund"),
                false, List.of("COMPLETED", "ERROR"), null, null)).isEqualTo(2);
    }

    /** The top-level toggle, as the per-filter JPQL writes it: the runs a PROCESS step started are left out. */
    @Test
    void theTopLevelToggleLeavesOutTheRunsAProcessStarted() {
        jdbc.update("UPDATE process_entity SET parent_step_execution_id = 'se-1', business_key = 'parent:se-1' WHERE id = 'p4'");
        var entityManager = context.getBean(jakarta.persistence.EntityManagerFactory.class).createEntityManager();
        try {
            var where = ProcessListingJpql.of(io.mateu.workflow.application.out.ProcessListingFilter.of(null, false)
                    .withTopLevelOnly(true));
            var query = entityManager.createQuery("select p.id from ProcessEntity p" + where.text() + " order by p.id",
                    String.class);
            where.params().forEach(query::setParameter);
            assertThat(query.getResultList()).containsExactly("p1", "p2", "p3");
        } finally {
            entityManager.close();
        }
    }

    @Test
    void theFlagsSwitchTheFiltersOff() {
        assertThat(search(true, List.of(""), true, List.of(""))).containsExactly("p1", "p2", "p3", "p4");
        assertThat(search(false, List.of("order", "invoice"), true, List.of(""))).containsExactly("p1", "p3", "p4");
        assertThat(search(true, List.of(""), false, List.of("COMPLETED"))).containsExactly("p1", "p3");
    }

    /** A sorted listing orders in the query, by the whitelisted column, both ways, missing values last. */
    @Test
    void theSortedListingOrdersInTheQuery() {
        jdbc.update("UPDATE process_entity SET name = 'b-name' WHERE id = 'p1'");
        jdbc.update("UPDATE process_entity SET name = 'A-name' WHERE id = 'p3'");
        jdbc.update("UPDATE process_entity SET name = NULL WHERE id = 'p2'");
        jdbc.update("UPDATE process_entity SET name = 'c-name' WHERE id = 'p4'");
        assertThat(sorted(io.mateu.workflow.application.out.ProcessListingSort.of("name", true)))
                .containsExactly("p3", "p1", "p4", "p2");
        assertThat(sorted(io.mateu.workflow.application.out.ProcessListingSort.of("name", false)))
                .containsExactly("p4", "p1", "p3", "p2");
        assertThat(sorted(io.mateu.workflow.application.out.ProcessListingSort.of("created", true)))
                .containsExactly("p1", "p2", "p3", "p4");
        assertThat(sorted(null)).containsExactly("p4", "p3", "p2", "p1");
    }

    private List<String> sorted(io.mateu.workflow.application.out.ProcessListingSort sort) {
        var entityManager = context.getBean(jakarta.persistence.EntityManagerFactory.class).createEntityManager();
        try {
            var where = ProcessListingJpql.of(io.mateu.workflow.application.out.ProcessListingFilter.of(null, false));
            var query = entityManager.createQuery("select p.id from ProcessEntity p" + where.text()
                    + ProcessListingJpql.orderBy(sort), String.class);
            where.params().forEach(query::setParameter);
            return query.getResultList();
        } finally {
            entityManager.close();
        }
    }
}
