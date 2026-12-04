package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.trigger.camel.CamelTriggerRoutes;
import io.mateu.workflow.trigger.camel.CamelTriggersProperties;
import org.apache.camel.CamelContext;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A message on a Camel endpoint starts a process through the real engine: trigger-camel's route hands it
 * to the InboundEventService, the definition's ordinary trigger matches it (filter, business key,
 * variables from the body and the headers), and the engine's receipts make a redelivery a duplicate.
 */
class CamelTriggersE2eTest extends AbstractE2eTest {

    @Autowired InboundEventService inbound;
    CamelContext camel;

    @BeforeEach
    void setUp() throws Exception {
        camel = new DefaultCamelContext();
        camel.start();
        var trigger = new CamelTriggersProperties.Trigger();
        trigger.setFrom("direct:partner-orders");
        trigger.setDestination("partner-orders");
        trigger.setType("partner.order.received");
        trigger.setIdHeader("orderRef");
        new CamelTriggerRoutes(Map.of("partner-orders", trigger), inbound::receive, true).addTo(camel);
    }

    @AfterEach
    void tearDown() {
        camel.stop();
    }

    private void send(String body, String ref) {
        camel.createProducerTemplate().sendBodyAndHeaders("direct:partner-orders", body,
                Map.of("orderRef", ref, "channel", "edi"));
    }

    @Test
    void aMessageStartsTheProcessWithVariablesFromItsBodyAndHeaders() {
        send("{\"orderId\": \"P-100\", \"amount\": 250}", "ref-100");

        var process = process("camel-order-P-100");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(process.getVariables()).extracting("name", "value").contains(
                org.assertj.core.groups.Tuple.tuple("orderId", "P-100"),
                org.assertj.core.groups.Tuple.tuple("channel", "edi"));
    }

    @Test
    void aRedeliveredMessageIsADuplicateAndAFilteredOneStartsNothing() {
        send("{\"orderId\": \"P-200\", \"amount\": 10}", "ref-200");
        send("{\"orderId\": \"P-200\", \"amount\": 10}", "ref-200");
        send("{\"orderId\": \"P-201\", \"amount\": 0}", "ref-201");

        assertThat(processRepository.findAllByBusinessKey("camel-order-P-200")).hasSize(1);
        assertThat(processRepository.findByBusinessKey("camel-order-P-201")).isEmpty();
    }
}
