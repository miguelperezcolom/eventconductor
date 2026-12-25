package io.mateu.workflow.infra.in.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.deployment.DefinitionCheckService;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.TaskReferenceResolver;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import io.mateu.workflow.infra.config.DirectoryImportProperties;
import io.mateu.workflow.infra.out.classpath.ClasspathTaskContractRepository;
import io.mateu.workflow.webhook.ImportedDefinitionsRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import java.util.Arrays;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** A model writes a definition with these tools: what they say has to be what the engine accepts. */
class DefinitionAuthoringMcpToolsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final WorkflowDefinitionRepository definitions = mock(WorkflowDefinitionRepository.class);
    private DefinitionAuthoringMcpTools tools;

    @BeforeEach
    void setUp() {
        tools = new DefinitionAuthoringMcpTools(new DefinitionCheckService(new ImportWorkflowDefinitionsFromDirectoryUseCase(
                mock(DirectoryImportProperties.class), definitions, mock(ImportedDefinitionsRegistry.class),
                new WorkflowDefinitionValidator(), new TaskReferenceResolver(new ClasspathTaskContractRepository()))));
    }

    @Test
    void thePublishedToolsAreExactlyThese() {
        assertThat(Arrays.stream(DefinitionAuthoringMcpTools.class.getDeclaredMethods())
                .filter(method -> method.isAnnotationPresent(Tool.class)).map(java.lang.reflect.Method::getName))
                .containsExactlyInAnyOrder("listStepTypes", "describeStepType", "validateWorkflow");
    }

    @Test
    void listsEveryTypeTheSchemaAcceptsAndNoOther() throws Exception {
        var schema = JSON.readTree(getClass().getResourceAsStream("/workflow-definition-schema.json"));
        var accepted = StreamSupport.stream(schema.at("/$defs/Step/properties/type/enum").spliterator(), false)
                .map(com.fasterxml.jackson.databind.JsonNode::asText).toList();

        assertThat(tools.listStepTypes().stepTypes()).extracting(DefinitionAuthoringMcpTools.StepTypeSummary::type)
                .containsExactlyInAnyOrderElementsOf(accepted);
    }

    @Test
    void theExampleItGivesIsValidWithoutWarnings() {
        var check = tools.validateWorkflow(tools.listStepTypes().example());

        assertThat(check.problems()).isEmpty();
        assertThat(check.warnings()).isEmpty();
        assertThat(check.valid()).isTrue();
    }

    @Test
    void checkingStoresNothing() {
        tools.validateWorkflow(tools.listStepTypes().example());

        verify(definitions, never()).save(any());
    }

    @Test
    void saysEverythingThatIsWrongAtOnce() {
        var check = tools.validateWorkflow("""
                name: Wrong
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: call, type: HTTP_CALL, name: Call, retires: 3, preconditionStepId: start}
                """);

        assertThat(check.valid()).isFalse();
        assertThat(check.problems()).hasSizeGreaterThanOrEqualTo(2)
                .anyMatch(problem -> problem.contains("retires")).anyMatch(problem -> problem.contains("http"));
    }

    @Test
    void refusesWhatOnlyTheEngineCanSee() {
        // Correct for the schema: that a precondition names a step that exists is not something it can say.
        var check = tools.validateWorkflow("""
                name: Dangling
                steps:
                  - {id: start, type: START, name: Start}
                  - {id: end, type: END, name: End, preconditionStepId: nowhere}
                """);

        assertThat(check.valid()).isFalse();
        assertThat(check.problems()).anyMatch(problem -> problem.contains("nowhere"));
    }

    @Test
    void whatIsNotADefinitionIsAProblemAndNotAnError() {
        assertThat(tools.validateWorkflow("").valid()).isFalse();
        assertThat(tools.validateWorkflow("just text").valid()).isFalse();
        assertThat(tools.validateWorkflow("name: [unclosed").valid()).isFalse();
    }

    @Test
    void describesTheFieldsOfOneTypeAndNotThoseOfTheOthers() throws Exception {
        var timer = JSON.readTree(tools.describeStepType("timer"));

        assertThat(timer.path("properties").has("until")).isTrue();
        assertThat(timer.path("properties").has("preconditions")).as("a common field, not repeated type by type").isFalse();
        assertThat(timer.path("properties").has("http")).isFalse();
        assertThat(timer.path("properties").has("lockName")).isFalse();
        // The shared shape its field points at comes with it.
        assertThat(timer.path("$defs").has("Moment")).isTrue();
        assertThat(timer.path("allOf").toString()).contains("untilVariable");
        assertThat(JSON.readTree(tools.describeStepType("LOCK")).path("properties").has("lockName")).isTrue();
    }

    @Test
    void everyFieldOfTheSchemaIsDescribedSomewhere() throws Exception {
        var schema = JSON.readTree(getClass().getResourceAsStream("/workflow-definition-schema.json"));
        var described = new java.util.TreeSet<String>();
        JSON.readTree(tools.describeStepType("COMMON")).path("properties").fieldNames().forEachRemaining(described::add);
        for (var type : tools.listStepTypes().stepTypes()) {
            JSON.readTree(tools.describeStepType(type.type())).path("properties").fieldNames().forEachRemaining(described::add);
        }
        var fields = new java.util.TreeSet<String>();
        schema.at("/$defs/Step/properties").fieldNames().forEachRemaining(fields::add);
        // Set by the engine, or kept only for old files.
        fields.removeAll(java.util.List.of("workflowDefinitionId", "parallel", "rollbackable"));

        assertThat(described).containsExactlyElementsOf(fields);
        assertThat(JSON.readTree(tools.describeStepType("COMMON")).path("properties").has("preconditions")).isTrue();
    }

    /** Each answer goes into a model's context: the fields of one type, not the whole schema every time. */
    @Test
    void anAnswerIsSmall() {
        assertThat(tools.listStepTypes().stepTypes()).allSatisfy(type ->
                assertThat(tools.describeStepType(type.type())).hasSizeLessThan(20_000));
    }

    @Test
    void anUnknownTypeIsAnsweredWithTheOnesThereAre() {
        assertThat(tools.describeStepType("MAGIC")).contains("HTTP_CALL").doesNotContain("REMOVED");
    }
}
