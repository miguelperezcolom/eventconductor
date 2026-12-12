package io.mateu.workflow.codegen;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ContractFromStepTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode step(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void a_step_without_a_task_gives_a_contract_named_after_it_with_typed_inputs_and_the_outputs_its_mapping_reads() {
        var contract = ContractFromStep.contract(step("""
                {"id": "charge", "type": "ACTION", "name": "Charge the guest", "topic": "payments",
                 "input": {"amount": "${booking.total}", "currency": "EUR", "attempts": 3, "rate": 0.21, "urgent": true,
                           "limits": {"daily": 500}, "tags": ["vip"], "arrival": "2027-05-01", "count": "${items.size()}",
                           "big": "${amount > 100}"},
                 "output": {"chargeId": "id", "chargedAt": "now", "summary": "{'id': id, 'amount': result.amount}",
                            "card": "result['card-last4']", "label": "'CONF-' + code"}}"""), "payments");

        assertThat(contract.toString()).isEqualTo(step("""
                {"id": "charge", "version": 1, "group": "payments", "topic": "payments", "description": "Charge the guest",
                 "input": {"amount": {"type": "string", "required": true}, "currency": {"type": "string", "required": true},
                           "attempts": {"type": "integer", "required": true}, "rate": {"type": "number", "required": true},
                           "urgent": {"type": "boolean", "required": true}, "limits": {"type": "object", "required": true},
                           "tags": {"type": "array", "items": {"type": "string"}, "required": true},
                           "arrival": {"type": "date", "required": true}, "count": {"type": "number", "required": true},
                           "big": {"type": "boolean", "required": true}},
                 "output": {"id": {"type": "string"}, "now": {"type": "string"}, "amount": {"type": "string"},
                            "card-last4": {"type": "string"}, "label": {"type": "string"}}}""").toString());
    }

    @Test
    void the_task_reference_gives_the_id_and_version_and_output_variables_the_outputs() {
        var contract = ContractFromStep.contract(step("""
                {"id": "s", "type": "ACTION", "task": "hold-room@3", "outputVariables": ["reference", "total"]}"""), null);

        assertThat(contract.get("id").asText()).isEqualTo("hold-room");
        assertThat(contract.get("version").asInt()).isEqualTo(3);
        assertThat(contract.get("group").asText()).isEqualTo("hold-room");
        assertThat(contract.get("topic").asText()).isEqualTo("hold-room");
        assertThat(contract.get("output").fieldNames()).toIterable().containsExactly("reference", "total");
        assertThat(contract.has("input")).isFalse();
        assertThat(ContractFromStep.applies(step("{\"type\": \"ACTION\"}"))).isTrue();
        assertThat(ContractFromStep.applies(step("{\"type\": \"HTTP_CALL\"}"))).isFalse();
    }

    @Test
    void the_task_reference_is_inserted_under_the_step_id_and_nothing_else_changes() {
        var workflow = """
                id: booking   # the booking flow
                steps:
                  - id: start
                    type: START

                  - id: charge          # money
                    type: ACTION
                    input:
                      amount: "${total}"
                  - type: ACTION
                    id: "notify"
                    name: Tell the guest
                """;

        assertThat(ContractFromStep.withTaskReference(workflow, "charge", "charge@1")).isEqualTo("""
                id: booking   # the booking flow
                steps:
                  - id: start
                    type: START

                  - id: charge          # money
                    task: charge@1
                    type: ACTION
                    input:
                      amount: "${total}"
                  - type: ACTION
                    id: "notify"
                    name: Tell the guest
                """);
        assertThat(ContractFromStep.withTaskReference(workflow, "notify", "notify@1"))
                .contains("    id: \"notify\"\n    task: notify@1\n    name: Tell the guest\n");
    }

    @Test
    void a_step_that_has_a_task_or_is_missing_is_left_alone() {
        var workflow = "steps:\n  - id: charge\n    type: ACTION\n    task: pay@2\n  - id: other\n    type: END\n";

        assertThat(ContractFromStep.withTaskReference(workflow, "charge", "charge@1")).isSameAs(workflow);
        assertThat(ContractFromStep.withTaskReference(workflow, "missing", "x@1")).isNull();
        assertThat(ContractFromStep.withTaskReference("{\"steps\": []}", "charge", "x@1")).isNull();
        assertThat(ContractFromStep.withTaskReference("steps:\r\n  - id: a\r\n    type: ACTION\r\n", "a", "a@1"))
                .isEqualTo("steps:\r\n  - id: a\r\n    task: a@1\r\n    type: ACTION\r\n");
    }
}
