package io.mateu.workflow.worker.camel;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.apache.camel.CamelContext;
import org.apache.camel.RoutesBuilder;
import org.apache.camel.builder.RouteBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CamelWorkerAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CamelWorkerAutoConfiguration.class));

    @Test
    void eachEndpointIsATask() {
        runner.withPropertyValues("workflow.camel.endpoints.audit.uri=seda:audit",
                        "workflow.camel.endpoints.price-check.uri=direct:price",
                        "workflow.camel.endpoints.price-check.exchange=in-out",
                        "workflow.camel.endpoints.price-check.result=price")
                .withBean(RoutesBuilder.class, () -> new RouteBuilder() {
                    @Override
                    public void configure() {
                        from("direct:price").setBody(constant("{\"amount\":12.5}"));
                    }
                })
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeansOfType(TaskRegistration.class).values())
                            .extracting(TaskRegistration::ref)
                            .containsExactlyInAnyOrder("camel-audit@1", "camel-price-check@1");
                    assertThat(context.getBean(CamelContext.class).getRoutes()).hasSize(1);
                    var handler = context.getBean(CamelWorkerAutoConfiguration.CamelEndpoints.class).handler("price-check");
                    assertThat(handler.handle(Map.of(), null)).containsEntry("price", Map.of("amount", new java.math.BigDecimal("12.5")));
                });
    }

    @Test
    void anEndpointWhoseComponentIsMissingFailsTheStartup() {
        runner.withPropertyValues("workflow.camel.endpoints.upload.uri=sftp://files.acme.com/inbox")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("sftp"));
    }

    @Test
    void aBadEndpointNameFailsTheStartup() {
        runner.withPropertyValues("workflow.camel.endpoints.Upload_X.uri=seda:x")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("lower case"));
    }

    @Test
    void withoutEndpointsNothingIsRegisteredAndDisabledLeavesTheModuleOut() {
        runner.run(context -> {
            assertThat(context.getBeansOfType(TaskRegistration.class)).isEmpty();
            assertThat(context).doesNotHaveBean(CamelContext.class);
        });
        runner.withPropertyValues("workflow.camel.enabled=false", "workflow.camel.endpoints.x.uri=seda:x")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(CamelWorkerAutoConfiguration.CamelEndpoints.class);
                    assertThat(context).doesNotHaveBean(CamelContext.class);
                });
    }
}
