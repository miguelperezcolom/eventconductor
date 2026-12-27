package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.JpaNodes;
import io.mateu.workflow.e2e.support.MissingKeyScenario;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** {@link MissingKeyScenario} on a SQL database, whose relay delivers from a table. */
class MissingKeyJpaNodesE2eTest extends MissingKeyScenario {

    private final List<String> database = JpaNodes.freshDatabase();

    @Override
    protected ConfigurableApplicationContext up(String... properties) {
        return JpaNodes.node(database, properties);
    }

    @Override
    protected void leaveItsFirstEventPending(String key) {
        node().getBean(io.mateu.workflow.infra.out.async.EmbeddedOutboxRelay.class).stop();
        started(key);
    }

    @Override
    protected long eventsSetAsideAsDefective() {
        return node().getBean(JdbcTemplate.class).queryForObject(
                "select count(*) from outbox_message_entity where status = 'Error'", Long.class);
    }

    /** A node deployed without its keys refuses to start, and has touched nothing by then. */
    @Test
    void aNodeWithoutAnyKeyRefusesToStartBeforeItTakesAnyEvent() {
        var before = up();
        before.getBean(io.mateu.workflow.infra.out.async.EmbeddedOutboxRelay.class).stop();
        before.getBean(ProcessOperationsService.class).start("sensitive-timer", "kept",
                List.of(new Variable("cardNumber", "4111111111111111")),
                new AuthorizationContext("ann", List.of(), List.of()), null);
        before.close();

        assertThatThrownBy(() -> up("--spring.config.location=optional:file:/nowhere/", "--workflow.mode=embedded",
                "--spring.main.web-application-type=none", "--workflow.cron-enabled=false"))
                .hasStackTraceContaining("workflow.encryption");

        try (var after = up()) {
            assertThat(after.getBean(JdbcTemplate.class).queryForObject(
                    "select count(*) from outbox_message_entity where status = 'Error'", Long.class)).isZero();
            await().atMost(java.time.Duration.ofSeconds(30)).untilAsserted(() -> assertThat(after.getBean(ProcessRepository.class)
                    .findByBusinessKey("kept").map(Process::getStatus)).contains(ProcessStatus.COMPLETED));
        }
    }

    /** Whatever order the beans are created in: the keys are checked before anything that walks the stored work exists. */
    @Test
    void theKeysAreCheckedBeforeAnyRelayOrSchedulerStarts() {
        try (var node = up()) {
            var beans = node.getBeanFactory();
            var walkers = new java.util.ArrayList<>(List.of(
                    beans.getBeanNamesForType(io.mateu.workflow.infra.in.scheduler.SchedulerPass.class)));
            walkers.addAll(List.of(beans.getBeanNamesForType(io.mateu.workflow.infra.out.async.EmbeddedOutboxRelay.class)));
            assertThat(walkers).hasSizeGreaterThan(5).allSatisfy(name ->
                    assertThat(beans.getBeanDefinition(name).getDependsOn()).contains("sensitiveVariablesStartupCheck"));
        }
    }
}
