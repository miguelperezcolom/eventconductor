package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A definition whose description runs to 2,000 characters loads like any other (V66). The column was
 * {@code varchar(255)} and the mapping declared no length, so on a database that enforces lengths the
 * classpath import failed on it, quietly, and the definition was simply not there. On H2, which does not
 * enforce VARCHAR lengths, this passes either way; CI runs it on MariaDB and Oracle (database-e2e), and the
 * column width itself is asserted by {@code UnboundedColumnsSchemaE2eTest} and the free-text column contracts.
 */
class LongDescriptionJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired WorkflowDefinitionRepository workflowDefinitionRepository;

    @Test
    void aDefinitionWithALongDescriptionIsLoadedWithItsWholeDescription() {
        var definition = workflowDefinitionRepository.findById("long-description");

        assertThat(definition).as("the classpath import stored the definition").isPresent();
        assertThat(definition.orElseThrow().description()).hasSize(2000);
    }
}
