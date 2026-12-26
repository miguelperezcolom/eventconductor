package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.trystep.TryStepService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The request bodies that carry variables, read as Spring's own JSON mapper reads them. */
class ExactDecimalsTest {

    private final JsonMapper mapper = JsonMapper.builder().build();

    @ParameterizedTest
    @ValueSource(classes = {ProcessApi.StartProcessRequest.class, ProcessApi.CompleteStepRequest.class,
            WorkerApiController.CompleteRequest.class, WorkerApiController.VariablesRequest.class,
            SyncInvocationController.StartBody.class, ProcessUpdateController.UpdateWithStartRequest.class,
            WorkflowExecutionController.TestRunRequest.class, TryStepService.TryStepRequest.class})
    void theDecimalsOfTheVariablesAreExact(Class<?> request) throws Exception {
        var body = mapper.readValue("{\"variables\":{\"amount\":1234567890123456.78,\"lines\":[{\"price\":1.10}]}}", request);
        var accessor = request.getMethod("variables");
        accessor.setAccessible(true);
        assertThat(accessor.invoke(body)).isEqualTo(Map.of("amount", new BigDecimal("1234567890123456.78"),
                "lines", List.of(Map.of("price", new BigDecimal("1.10")))));
    }

    @Test
    void everythingElseIsReadAsItWas() throws Exception {
        var json = "{\"variables\":{\"i\":1,\"l\":9007199254740993,\"b\":true,\"s\":\"1.10\",\"n\":null,\"o\":{\"a\":[1,\"x\",null,{}]},\"e\":[]}}";
        assertThat(mapper.readValue(json, SyncInvocationController.StartBody.class).variables())
                .isEqualTo(mapper.readValue(json, Map.class).get("variables"));
    }

    @Test
    void anUpdatesPayloadIsExactToo() {
        var body = mapper.readValue("{\"payload\":{\"amount\":1.10}}", ProcessUpdateController.UpdateWithStartRequest.class);
        assertThat(body.payload()).isEqualTo(Map.of("amount", new BigDecimal("1.10")));
        assertThat(mapper.readValue("{\"payload\":7}", ProcessUpdateController.UpdateWithStartRequest.class).payload()).isEqualTo(7);
        assertThat(mapper.readValue("{\"payload\":null}", ProcessUpdateController.UpdateWithStartRequest.class).payload()).isNull();
    }
}
