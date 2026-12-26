package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.ProcessesHttp;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

/** The definition of guides/searching-and-bulk-operations, as printed there, and its six attributes. */
class SearchAttributeExampleE2eTest extends AbstractE2eTest {

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ProcessOperationsService operations;

    private ProcessesHttp started(String key) {
        Definitions.deploy(definitions, """
                id: search-example
                name: Order fulfilment
                searchAttributes:
                  customerId: "${customerId}"
                  amount:   { value: "${total}", type: number }
                  placedOn: { value: "${placedOn}", type: date }
                  region:   { value: "${address.region}" }
                  note:     { value: "order ${businessKey}: ${comment}", type: text }
                  vip:      { value: "${total > 1000}", type: bool }
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: end, type: END, name: End, preconditionStepId: start }
                """);
        createProcess("search-example", key, new Variable("customerId", "C-9"), new Variable("total", "1200.50"),
                new Variable("placedOn", "2026-10-18"), new Variable("address", "{\"region\":\"EU\"}"), new Variable("comment", "rush"));
        return new ProcessesHttp(operations);
    }

    @Test
    void controlTheOtherFourFindTheProcess() throws Exception {
        var http = started("search-control");
        for (var query : new String[]{"customerId = C-9", "amount > 1000", "placedOn = 2026-10-18", "note = rush"}) {
            assertThat(ProcessesHttp.json(http.get("?businessKey=search-control", "query", query)).path("totalElements").asInt()).as(query).isEqualTo(1);
        }
    }

    @Test
    void theRegionOfTheAddressFindsTheProcess() throws Exception {
        assertThat(ProcessesHttp.json(started("search-region").get("?businessKey=search-region", "query", "region = EU"))
                .path("totalElements").asInt()).isEqualTo(1);
    }

    @Test
    void theVipFlagOfTheGuideFindsTheProcess() throws Exception {
        assertThat(ProcessesHttp.json(started("search-vip").get("?businessKey=search-vip", "query", "vip = true"))
                .path("totalElements").asInt()).isEqualTo(1);
    }
}
