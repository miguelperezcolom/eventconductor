package io.mateu.workflow.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.camel.CamelWorkerAutoConfiguration.CamelEndpoints;
import io.mateu.workflow.worker.camel.CamelWorkerProperties;
import org.apache.camel.CamelContext;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The "Coming from Apache Camel" guide's example, end to end through the real engine: a request-reply to
 * a Camel route (an application-defined {@code direct:} route) prices an order, then a fire-and-forget
 * message records the quote. The endpoints are configured as an application would, in a properties
 * object, and served through the worker runtime's TaskDispatcher.
 */
class CamelEndpointsE2eTest extends AbstractE2eTest {

    CamelContext camel;
    final AtomicBoolean pricingDown = new AtomicBoolean();

    @BeforeEach
    void setUp() throws Exception {
        camel = new DefaultCamelContext();
        camel.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:pricing").process(exchange -> {
                    if (pricingDown.get()) {
                        throw new IllegalStateException("pricing service unavailable");
                    }
                    var request = exchange.getIn().getBody(String.class);
                    var quantity = Integer.parseInt(exchange.getIn().getHeader("quantity", String.class));
                    exchange.getMessage().setBody("{\"sku\": \"" + exchange.getIn().getHeader("sku") + "\", \"total\": "
                            + (quantity * 12.5) + ", \"request\": " + request + "}");
                });
            }
        });
        camel.start();

        // workflow.camel.*
        var properties = new CamelWorkerProperties();
        var pricing = new CamelWorkerProperties.Endpoint();
        pricing.setUri("direct:pricing");
        pricing.setExchange(CamelWorkerProperties.Exchange.IN_OUT);
        pricing.setHeaders(Map.of("sku", "${sku}", "quantity", "${quantity}"));
        pricing.setResult("price");
        properties.getEndpoints().put("price-check", pricing);
        var audit = new CamelWorkerProperties.Endpoint();
        audit.setUri("mock:quotes");
        audit.setBody("sku");
        audit.setFormat(io.mateu.workflow.worker.camel.CamelPayloads.Format.TEXT);
        properties.getEndpoints().put("quote-audit", audit);
        var endpoints = new CamelEndpoints(properties, camel);

        var sink = new TaskReplySink() {
            public void running(TaskExecutionRequested task) { }
            public void completed(TaskExecutionRequested task, List<Variable> variables) {
                updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        variables.stream().map(v -> new io.mateu.workflow.domain.aggregates.Variable(v.name(), v.value())).toList(),
                        "", StepExecutionStatus.COMPLETED));
            }
            public void failed(TaskExecutionRequested task, List<Variable> variables, String reason) {
                updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        List.of(), reason, StepExecutionStatus.ERROR));
            }
        };
        var dispatcher = new TaskDispatcher(new TaskRegistry(List.of(endpoints.registration("price-check"),
                endpoints.registration("quote-audit"))), sink, Cancellations.NONE, new ObjectMapper(), true);
        for (var step : List.of("quote", "audit")) {
            worker.on(step, (request, callback, invocation) -> dispatcher.dispatch(request));
        }
    }

    @AfterEach
    void tearDown() {
        camel.stop();
    }

    @Test
    void theRouteRepliesThePriceAndTheQuoteIsRecorded() throws Exception {
        var quotes = camel.getEndpoint("mock:quotes", MockEndpoint.class);
        quotes.expectedBodiesReceived("SKU-9");

        createProcess("camel-price-quote", "quote-1",
                new Variable("sku", "SKU-9"),
                new Variable("quantity", "4"));

        var process = process("quote-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        var price = process.getVariables().stream().filter(v -> v.name().equals("price")).findFirst().orElseThrow();
        assertThat(new ObjectMapper().readTree(String.valueOf(price.value())).get("total").asDouble()).isEqualTo(50.0);
        quotes.assertIsSatisfied();
    }

    @Test
    void aFailingRouteIsRetryableSoTheEngineSchedulesARetryAndNothingIsRecorded() {
        pricingDown.set(true);
        var quotes = camel.getEndpoint("mock:quotes", MockEndpoint.class);

        createProcess("camel-price-quote", "quote-2", new Variable("sku", "SKU-9"), new Variable("quantity", "4"));

        assertThat(step("quote-2", "quote").getStatus()).isEqualTo(StepExecutionStatus.AWAITING_RETRY);
        assertThat(String.join("\n", errorsOf("quote-2"))).contains("pricing service unavailable");
        assertThat(worker.invocationsOf("audit")).isZero();
        assertThat(quotes.getReceivedCounter()).isZero();
        // Its retry is due in about a second: cancelled, so it does not run during a later test, through that
        // test's worker and route (it once recorded a second quote in the next test's mock endpoint).
        cancelProcessUseCase.handle(new io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand(
                process("quote-2").getId()));
    }

    @Test
    void aMissingVariableFailsTheStepAtOnceWithoutSpendingItsRetries() {
        createProcess("camel-price-quote", "quote-3", new Variable("sku", "SKU-9"));

        assertThat(step("quote-3", "quote").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(worker.invocationsOf("quote")).isEqualTo(1);
        assertThat(String.join("\n", errorsOf("quote-3"))).contains("quantity");
    }
}
