package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.BatchOperationService;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.SearchAndBatchScenario;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.out.persistence.ProcessSearchAttributeEntityRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Search attributes and batch operations on the durable path (embedded + JPA on H2): the attributes are
 * stored in process_search_attribute at every save, the listing narrows by them in SQL, and the batch
 * runner walks the filter under the database lock, its commands carried out through the outbox.
 */
class SearchAndBatchJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired ProcessOperationsService processOperationsService;
    @Autowired BatchOperationService batchOperationService;
    @Autowired ProcessSearchAttributeEntityRepository attributeRows;

    @Test
    void processesAreFoundByTheirAttributesAndABatchActsOnExactlyThose() throws Exception {
        SearchAndBatchScenario.run("search-jpa-", worker, processRepository, processOperationsService,
                batchOperationService, key -> process(key).getStatus());
        // Five attributes per process, kept in step with its variables.
        assertThat(attributeRows.findAllByProcessId(process("search-jpa-0").getId())).hasSize(5);
    }

    /**
     * A filter's text is text. The store matched it with LIKE and nothing escaped it, so {@code _} stood for
     * any character and {@code %} for anything: a batch told to cancel {@code ord_1} cancelled {@code ordX1}
     * and {@code ord-1} with it, and one filtered by {@code %} — every process there is — passed for a
     * filtered batch.
     */
    @Test
    void aFiltersTextIsMatchedLiterallyByTheListingAndByABatch() throws Exception {
        var http = new io.mateu.workflow.e2e.support.ProcessesHttp(processOperationsService);
        worker.on("wait", TestWorker.deferForever());
        var keys = java.util.List.of("ord_1", "ordX1", "ord-1", "ord%1", "ord!1", "other");
        for (var key : keys) {
            assertThat(http.start("{\"definitionId\": \"cancel\", \"businessKey\": \"" + key + "\"}").getStatus()).isEqualTo(201);
        }
        for (var key : keys) {
            awaitStatus(key, io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING);
        }

        assertThat(listed(http, "businessKey", "ord_1")).containsExactly("ord_1");
        assertThat(listed(http, "businessKey", "%")).containsExactly("ord%1");
        assertThat(listed(http, "businessKey", "d!")).containsExactly("ord!1");
        assertThat(listed(http, "q", "ord%1")).containsExactly("ord%1");
        assertThat(listed(http, "q", "_")).containsExactly("ord_1");

        var batch = batchOperationService.create(io.mateu.workflow.domain.batch.BatchOperationType.CANCEL,
                new io.mateu.workflow.domain.batch.BatchOperationFilter(null, null, null, null, null, "ord_1", null, false, null),
                null, null);
        assertThat(batch.matched()).isEqualTo(1);
        org.awaitility.Awaitility.await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(batchOperationService.get(batch.id()).orElseThrow().status())
                        .isEqualTo(io.mateu.workflow.domain.batch.BatchOperationStatus.COMPLETED));
        awaitStatus("ord_1", io.mateu.workflow.domain.aggregates.ProcessStatus.CANCELLED);

        // A filter of "%" is a filter — the keys with a percent sign — and no longer "everything".
        var percent = batchOperationService.create(io.mateu.workflow.domain.batch.BatchOperationType.CANCEL,
                new io.mateu.workflow.domain.batch.BatchOperationFilter(null, null, null, null, null, "%", null, false, null),
                null, null);
        assertThat(percent.matched()).isEqualTo(1);
        org.awaitility.Awaitility.await().atMost(TIMEOUT).untilAsserted(() ->
                assertThat(batchOperationService.get(percent.id()).orElseThrow().status())
                        .isEqualTo(io.mateu.workflow.domain.batch.BatchOperationStatus.COMPLETED));
        awaitStatus("ord%1", io.mateu.workflow.domain.aggregates.ProcessStatus.CANCELLED);
        for (var untouched : java.util.List.of("ordX1", "ord-1", "ord!1", "other")) {
            assertThat(process(untouched).getStatus()).as(untouched)
                    .isEqualTo(io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING);
        }
    }

    private static java.util.List<String> listed(io.mateu.workflow.e2e.support.ProcessesHttp http, String parameter,
                                                 String value) throws Exception {
        var keys = new java.util.ArrayList<String>();
        io.mateu.workflow.e2e.support.ProcessesHttp.json(http.get("", parameter, value)).path("content")
                .forEach(row -> keys.add(row.path("businessKey").asText()));
        return keys;
    }

    /**
     * Attributes belong to the process, not to a forEach iteration: the iteration's item ({@code room}) is
     * laid over the variables for that iteration only and is never indexed, while what the loop leaves in
     * the process (its output) is.
     */
    @Test
    void searchAttributesAreThoseOfTheProcessNotOfAForEachIteration() {
        worker.on("reserve", (req, cb, n) -> cb.complete(java.util.List.of(TestWorker.var("reservationId",
                "R-" + req.variables().stream().filter(v -> "room".equals(v.name())).findFirst().orElseThrow().value()))));

        createProcess("foreach-searchable", "fes-1", new io.mateu.workflow.dtos.Variable("guest", "G-1"),
                new io.mateu.workflow.dtos.Variable("rooms", "[\"101\",\"102\"]"));

        awaitStatus("fes-1", io.mateu.workflow.domain.aggregates.ProcessStatus.COMPLETED);
        var rows = attributeRows.findAllByProcessId(process("fes-1").getId()).stream()
                .map(io.mateu.workflow.infra.out.persistence.ProcessSearchAttributeEntity::toValue).toList();
        assertThat(rows).extracting(io.mateu.workflow.search.SearchAttributeValue::name)
                .containsExactlyInAnyOrder("guest", "reservations");
        assertThat(rows).filteredOn(v -> v.name().equals("reservations")).singleElement()
                .satisfies(v -> assertThat(v.keyword()).contains("R-101").contains("R-102"));
    }
}
