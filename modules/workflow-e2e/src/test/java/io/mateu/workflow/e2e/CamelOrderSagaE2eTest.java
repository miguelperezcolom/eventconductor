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
import io.mateu.workflow.worker.camel.CamelPayloads;
import io.mateu.workflow.worker.camel.CamelWorkerAutoConfiguration.CamelEndpoints;
import io.mateu.workflow.worker.camel.CamelWorkerProperties;
import org.apache.camel.CamelContext;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The guide's full example: a saga across partners reached through Camel. The warehouse is a
 * request-reply route that returns a reservation; the invoice goes to the partner as CSV; when the
 * partner cannot take it, the engine runs the compensation — a message that releases the reservation,
 * built from the reservation the warehouse replied — and the process ends COMPENSATED.
 */
class CamelOrderSagaE2eTest extends AbstractE2eTest {

    CamelContext camel;
    final AtomicBoolean partnerDown = new AtomicBoolean();
    final List<String> invoices = new CopyOnWriteArrayList<>();
    final List<String> releases = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        camel = new DefaultCamelContext();
        camel.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:warehouse").setBody(constant("{\"reservationId\": \"R-77\"}"));
                from("direct:partner-inbox").process(exchange -> {
                    if (partnerDown.get()) {
                        throw new IllegalStateException("partner SFTP refused the connection");
                    }
                    invoices.add(exchange.getIn().getHeader("CamelFileName") + "|" + exchange.getIn().getBody(String.class));
                });
                from("direct:warehouse-release").process(exchange -> releases.add(exchange.getIn().getBody(String.class)));
            }
        });
        camel.start();

        // workflow.camel.endpoints.* — the YAML of the guide, as a properties object
        var properties = new CamelWorkerProperties();
        var reserve = new CamelWorkerProperties.Endpoint();
        reserve.setUri("direct:warehouse");
        reserve.setExchange(CamelWorkerProperties.Exchange.IN_OUT);
        reserve.setBody("items");
        reserve.setResult("reservation");
        properties.getEndpoints().put("reserve-stock", reserve);
        var invoice = new CamelWorkerProperties.Endpoint();
        invoice.setUri("direct:partner-inbox");
        invoice.setBody("items");
        invoice.setFormat(CamelPayloads.Format.CSV);
        invoice.setHeaders(Map.of("CamelFileName", "invoice-${orderId}.csv"));
        properties.getEndpoints().put("deliver-invoice", invoice);
        var release = new CamelWorkerProperties.Endpoint();
        release.setUri("direct:warehouse-release");
        release.setBody("reservation");
        properties.getEndpoints().put("release-stock", release);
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
        var dispatcher = new TaskDispatcher(new TaskRegistry(List.of(endpoints.registration("reserve-stock"),
                endpoints.registration("deliver-invoice"), endpoints.registration("release-stock"))),
                sink, Cancellations.NONE, new ObjectMapper(), true);
        for (var step : List.of("reserve", "invoice", "release")) {
            worker.on(step, (request, callback, invocation) -> dispatcher.dispatch(request));
        }
    }

    @AfterEach
    void tearDown() {
        camel.stop();
    }

    private static final String ITEMS = "[{\"sku\":\"A-1\",\"quantity\":2},{\"sku\":\"B-7\",\"quantity\":1}]";

    @Test
    void theOrderIsReservedAndTheInvoiceDeliveredAsCsv() {
        createProcess("camel-order-saga", "saga-1", new Variable("orderId", "O-1"), new Variable("items", ITEMS));

        assertThat(process("saga-1").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(invoices).containsExactly("invoice-O-1.csv|sku,quantity\nA-1,2\nB-7,1\n");
        assertThat(releases).isEmpty();
    }

    @Test
    void whenThePartnerCannotTakeTheInvoiceTheReservationIsReleased() {
        partnerDown.set(true);

        createProcess("camel-order-saga", "saga-2", new Variable("orderId", "O-2"), new Variable("items", ITEMS));

        assertThat(process("saga-2").getStatus()).isEqualTo(ProcessStatus.COMPENSATED);
        assertThat(invoices).isEmpty();
        assertThat(releases).hasSize(1);
        assertThat(releases.get(0)).contains("R-77");
    }
}
