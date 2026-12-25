package io.mateu.workflow.infra.in.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.mateu.workflow.application.deployment.DefinitionCheckService;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.mcp.McpSystemContext;
import io.mateu.workflow.mcp.McpTools;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * What a model needs to write a workflow definition: which steps there are, what each takes, and whether what it
 * wrote would be accepted. Nothing here stores or starts anything: a definition reaches the engine by the ways it
 * always has (a file in git or a directory, or the deployment API), put there by somebody allowed to.
 */
@Component
public class DefinitionAuthoringMcpTools implements McpTools, McpSystemContext {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEFS = "#/$defs/";
    /** How the schema says that a field is for some types: "TIMER only: …", "ACTION, USER_TASK and PROCESS: …". */
    private static final Pattern FOR_TYPES = Pattern.compile(
            "^([A-Z][A-Z_]+(?: only)?(?:(?:, | and | ?/ ?)[A-Z][A-Z_]+(?: only)?)*)(?: \\([^)]*\\))?:");

    /** A whole definition, small enough to imitate. */
    static final String EXAMPLE = """
            id: expense-approval
            name: Expense approval
            steps:
              - id: start
                type: START
                name: Start
              - id: large
                type: CHOICE
                name: Is it a large expense?
                preconditionStepId: start
              - id: approve
                type: USER_TASK
                name: Review the expense
                formId: expense-review
                preconditions:
                  - stepId: large
                    expression: amount > 1000
              - id: approve-small
                type: TRANSFORM
                name: Small expenses need no review
                set:
                  approved: true
                preconditions:
                  - stepId: large
              - id: decided
                type: JOIN
                joinType: XOR
                name: Decided
                preconditionStepIds: [approve, approve-small]
              - id: notify
                type: ACTION
                name: Tell the employee
                topic: notifications
                retries: 3
                preconditionStepId: decided
              - id: end
                type: END
                name: End
                preconditionStepId: notify
            """;

    /** Set by the engine, or kept only so that old files still load. */
    private static final Set<String> NOT_TO_WRITE = Set.of("workflowDefinitionId", "parallel");
    /** Fields of some types only whose description does not begin by saying so. */
    private static final Map<String, Set<String>> OF_TYPES = Map.of(
            "formId", Set.of("USER_TASK"),
            "ruleId", Set.of("RULE"),
            "childWorkflowDefinitionId", Set.of("PROCESS"),
            "onEvent", Set.of("WAIT_FOR_MESSAGE"),
            "awaitReply", Set.of("HTTP_CALL", "PUBLISH_EVENT"),
            "compensateLosers", Set.of("JOIN"),
            "agent", Set.of("AGENT"));
    private static final String COMMON = "COMMON";
    private static final List<StepType> TYPES = Arrays.stream(StepType.values()).filter(type -> type != StepType.REMOVED).toList();

    private final DefinitionCheckService checks;
    private final JsonNode schema;

    public DefinitionAuthoringMcpTools(DefinitionCheckService checks) {
        this.checks = checks;
        try (var in = new ClassPathResource("workflow-definition-schema.json").getInputStream()) {
            this.schema = JSON.readTree(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public String getSystemContext() {
        return """
                Escribir definiciones de workflow:
                - listStepTypes da los tipos de paso y un ejemplo completo; describeStepType da los campos propios de un tipo, y con COMMON los que comparten todos (léelos una vez); validateWorkflow dice si el motor aceptaría una definición (YAML o JSON), con las mismas comprobaciones que una importación, sin guardarla.
                - Usa siempre validateWorkflow antes de dar por buena una definición, y corrige lo que diga hasta que sea válida.
                - Estas herramientas no publican nada. Entrega el YAML a la persona para que lo revise y lo suba a su repositorio como <id>.ec.yaml.
                """;
    }

    public record StepTypeSummary(String type, String description) {}

    public record StepTypes(List<StepTypeSummary> stepTypes, String example) {}

    @Tool(description = "List the step types a workflow definition can use, with what each is for, and a complete small"
            + " definition in YAML as an example. Start here to write a workflow; describeStepType gives a type's fields.")
    public StepTypes listStepTypes() {
        return new StepTypes(TYPES.stream().map(type -> new StepTypeSummary(type.name(), summary(type))).toList(), EXAMPLE);
    }

    @Tool(description = "The fields that only steps of one type have, as a JSON Schema with their descriptions, defaults"
            + " and what is required. type: one of listStepTypes, such as HTTP_CALL; or COMMON for the fields any step can"
            + " have (preconditions and their expressions, timeout, retries, compensation…): read those once.")
    public String describeStepType(@ToolParam(description = "The step type, such as HTTP_CALL, or COMMON") String type) {
        var name = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        var stepType = TYPES.stream().filter(known -> known.name().equals(name)).findFirst().orElse(null);
        if (stepType == null && !COMMON.equals(name)) {
            return "There is no step type '" + type + "'. The types are: " + TYPES + ", and COMMON for the fields they share.";
        }
        var step = schema.at("/$defs/Step");
        var out = JSON.createObjectNode();
        out.put("type", name);
        out.put("description", stepType == null ? "The fields any step can have."
                : summary(stepType) + " Any step can also have the fields of COMMON.");
        var fields = out.putObject("properties");
        step.path("properties").properties().forEach(field -> {
            if (!field.getValue().path("deprecated").asBoolean() && !NOT_TO_WRITE.contains(field.getKey())
                    && typesOf(field.getKey(), field.getValue()).contains(name)) {
                fields.set(field.getKey(), field.getValue());
            }
        });
        out.set("required", step.path("required"));
        // What this type requires on top, as the schema states it (one of several fields, for some types).
        var also = JSON.createArrayNode();
        step.path("allOf").forEach(rule -> {
            if (name.equals(rule.at("/if/properties/type/const").asText())) {
                also.add(rule.path("then"));
            }
        });
        if (!also.isEmpty()) {
            out.set("allOf", also);
        }
        addReferenced(out);
        return out.toString();
    }

    @Tool(description = "Check a workflow definition (YAML or JSON) against everything the engine checks when it imports"
            + " one, without storing or starting it. Returns valid, the problems that would have it refused and warnings."
            + " Correct it and check again until it is valid; then give the YAML to the person, who publishes it.")
    public DefinitionCheckService.Check validateWorkflow(
            @ToolParam(description = "The whole definition, as YAML or JSON") String definition) {
        InputLimits.checkText(definition == null ? "" : definition, "workflow definition");
        return checks.check(definition);
    }

    /** The types a field is for; {@value #COMMON} when it is not for some only. */
    private static Collection<String> typesOf(String field, JsonNode definition) {
        if (OF_TYPES.containsKey(field)) {
            return OF_TYPES.get(field);
        }
        var types = FOR_TYPES.matcher(definition.path("description").asText());
        return types.find() ? List.of(types.group(1).split("[^A-Z_]+")) : List.of(COMMON);
    }

    /** The shared definitions the fields point at, and those they point at in turn. */
    private void addReferenced(ObjectNode out) {
        var defs = JSON.createObjectNode();
        var pending = new ArrayList<JsonNode>(List.of(out));
        while (!pending.isEmpty()) {
            var names = new TreeSet<String>();
            pending.removeLast().findValuesAsText("$ref").stream().filter(ref -> ref.startsWith(DEFS))
                    .map(ref -> ref.substring(DEFS.length())).forEach(names::add);
            for (var name : names) {
                // An inline body is made of steps again: described by this same tool, type by type.
                if (!defs.has(name) && !"Step".equals(name)) {
                    defs.set(name, schema.path("$defs").path(name));
                    pending.add(defs.get(name));
                }
            }
        }
        if (!defs.isEmpty()) {
            out.set("$defs", defs);
        }
    }

    /** A switch without a default: a type added to the engine does not compile until it is described here. */
    static String summary(StepType type) {
        return switch (type) {
            case START -> "Entry point, at most one and with no preconditions; completes when the process is created.";
            case ACTION -> "Sends a task to a worker (topic, or a task contract in task) and waits for its answer, whose variables go into the process.";
            case USER_TASK -> "Creates a task for a person with the form formId and waits until they submit it.";
            case TIMER -> "Waits for a duration, or until a moment, durably.";
            case WAIT_FOR_MESSAGE -> "Waits for an external message with a name and a correlation key.";
            case SEND_MESSAGE -> "Sends a message to the processes waiting for it, and goes on.";
            case RULE -> "Evaluates the business rule ruleId over the process variables; its outputs go into the process.";
            case PROCESS -> "Runs another workflow, by id or written in line, as a child process and waits for it.";
            case FORK -> "Starts all its successors at once, as parallel branches.";
            case JOIN -> "Where branches meet: AND waits for all of them, XOR goes on with the first to arrive.";
            case CHOICE -> "Takes exactly one of its successors: the first whose link expression holds; the one without an expression is the default.";
            case END -> "Ends the process as COMPLETED; with compensate true, ends it by undoing what it did.";
            case DYNAMIC -> "Like ACTION, but the worker may answer with new steps to add to the running process.";
            case LOCK -> "Takes a named lock for a key, waiting its turn, so one process at a time works on it.";
            case UNLOCK -> "Releases a lock taken by a LOCK step.";
            case REPLY -> "Answers whoever started the process synchronously; the process goes on.";
            case PUBLISH_EVENT -> "Publishes a domain event built from the process's variables.";
            case HTTP_CALL -> "Calls an HTTP endpoint and maps the response into variables, with no worker to write.";
            case LLM_CALL -> "Asks a language model and maps its answer, text or JSON valid against a schema, into variables.";
            case AGENT -> "Gives a task to an agent published in the agent catalogue and waits for its result.";
            case TRANSFORM -> "Computes variables from the process's own, with no worker.";
            case CONTINUE_AS_NEW -> "Ends this run and starts a fresh one with the same business key and the variables it carries, for processes that never end.";
            case REMOVED -> throw new IllegalArgumentException("Not a type a definition can use");
        };
    }
}
