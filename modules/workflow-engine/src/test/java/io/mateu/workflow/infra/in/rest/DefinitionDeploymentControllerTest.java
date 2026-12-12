package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.deployment.DefinitionDeploymentService;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.TaskReferenceResolver;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.aggregates.WorkflowStatus;
import io.mateu.workflow.infra.config.DeploymentProperties;
import io.mateu.workflow.infra.config.DirectoryImportProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.out.classpath.ClasspathTaskContractRepository;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.webhook.InMemoryImportedDefinitionsRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The deployment API through HTTP: each way in (API key, Basic/OAuth2 identity, local opt-in), and what it deploys. */
class DefinitionDeploymentControllerTest {

    static final String DEPLOYER = "eventconductor-deployer";
    static final String SCOPE = "eventconductor.deploy";
    static final String KEY = "s3cret-deploy-key";

    static final String YAML = """
            name: Hola
            steps:
              - id: start
                type: START
                name: Start
              - id: end
                type: END
                name: End
                preconditionStepId: start
            """;

    /** An in-memory repository that versions as the real one does: a new version only when the content changed. */
    final Map<String, WorkflowDefinition> rows = new HashMap<>();
    final WorkflowDefinitionRepository definitions = mock(WorkflowDefinitionRepository.class);
    final InMemoryImportedDefinitionsRegistry registry = new InMemoryImportedDefinitionsRegistry();
    final MessageApiProperties access = new MessageApiProperties();
    final DeploymentProperties properties = new DeploymentProperties();
    final AtomicReference<AuthorizationContext> caller = new AtomicReference<>();
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        when(definitions.findById(anyString())).thenAnswer(call -> Optional.ofNullable(rows.get((String) call.getArgument(0))));
        when(definitions.save(any())).thenAnswer(call -> {
            WorkflowDefinition next = call.getArgument(0);
            var previous = rows.get(next.id());
            int version = previous == null ? 1
                    : sameContent(previous, next) ? previous.version() : previous.version() + 1;
            rows.put(next.id(), next.withVersion(version));
            return next.id();
        });
        access.setAllowAnonymous(true);
        properties.setEnabled(true);
        properties.setRequiredRoles(List.of(DEPLOYER));
        properties.setApiKeys(Map.of("ci", KEY,
                "hashed", "{sha256}" + DefinitionDeploymentController.sha256Hex("another-key")));
        var importer = new ImportWorkflowDefinitionsFromDirectoryUseCase(mock(DirectoryImportProperties.class), definitions,
                registry, new WorkflowDefinitionValidator(), new TaskReferenceResolver(new ClasspathTaskContractRepository()));
        var service = new DefinitionDeploymentService(importer, definitions, registry);
        var beans = new StaticListableBeanFactory();
        beans.addBean("caller", (CallerResolver) caller::get);
        mvc = MockMvcBuilders.standaloneSetup(new DefinitionDeploymentController(service, properties, access,
                beans.getBeanProvider(CallerResolver.class))).build();
    }

    private static boolean sameContent(WorkflowDefinition a, WorkflowDefinition b) {
        return a.withVersion(0).equals(b.withVersion(0));
    }

    private org.springframework.test.web.servlet.ResultActions deploy(String id, String body, String key) throws Exception {
        var request = put("/workflow/api/definitions/" + id).contentType(MediaType.TEXT_PLAIN).content(body);
        if (key != null) request.header("X-Api-Key", key);
        return mvc.perform(request);
    }

    // --- who may deploy -------------------------------------------------------------------------

    @Test
    void disabledIsNotFound() throws Exception {
        properties.setEnabled(false);
        deploy("hola", YAML, KEY).andExpect(status().isNotFound());
    }

    @Test
    void aDeploymentApiKeyDeploysAndIsWhoDeployed() throws Exception {
        deploy("hola", YAML, KEY).andExpect(status().isCreated())
                .andExpect(header().string("Location", "/workflow/api/definitions/hola"))
                .andExpect(jsonPath("$.id").value("hola"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.created").value(true));
        assertThat(rows).containsKey("hola");
    }

    @Test
    void aKeyStoredAsItsSha256Matches() throws Exception {
        deploy("hola", YAML, "another-key").andExpect(status().isCreated());
    }

    @Test
    void aWrongKeyAndNoIdentityIs401() throws Exception {
        deploy("hola", YAML, "wrong").andExpect(status().isUnauthorized());
        deploy("hola", YAML, null).andExpect(status().isUnauthorized());
        assertThat(rows).isEmpty();
    }

    @Test
    void theEngineApiKeyIsNotADeploymentKey() throws Exception {
        access.setApiKey("engine-key");
        // The engine key passes the API gate but carries no identity: still 401.
        deploy("hola", YAML, "engine-key").andExpect(status().isUnauthorized());
        // And with an engine key configured, a missing or wrong key is refused by the gate.
        deploy("hola", YAML, "wrong").andExpect(status().isUnauthorized());
    }

    @Test
    void aBasicOrOAuthCallerNeedsTheDeployRole() throws Exception {
        caller.set(new AuthorizationContext("bob", List.of(), List.of("reader")));
        deploy("hola", YAML, null).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value(containsString(DEPLOYER)));
        caller.set(new AuthorizationContext("alice", List.of(), List.of(DEPLOYER)));
        deploy("hola", YAML, null).andExpect(status().isCreated());
    }

    @Test
    void anOAuthCallerNeedsEveryRequiredScope() throws Exception {
        properties.setRequiredRoles(List.of());
        properties.setRequiredScopes(List.of(SCOPE));
        caller.set(new AuthorizationContext("svc-ci", List.of("openid"), List.of()));
        deploy("hola", YAML, null).andExpect(status().isForbidden());
        caller.set(new AuthorizationContext("svc-ci", List.of("openid", SCOPE), List.of()));
        deploy("hola", YAML, null).andExpect(status().isCreated());
    }

    @Test
    void withNoRoleOrScopeConfiguredOnlyKeysDeploy() throws Exception {
        properties.setRequiredRoles(List.of());
        caller.set(new AuthorizationContext("alice", List.of(), List.of(DEPLOYER)));
        deploy("hola", YAML, null).andExpect(status().isForbidden());
        deploy("hola", YAML, KEY).andExpect(status().isCreated());
    }

    @Test
    void allowUnidentifiedLetsAnonymousDeploy() throws Exception {
        properties.setAllowUnidentified(true);
        deploy("hola", YAML, null).andExpect(status().isCreated());
    }

    // --- what it deploys ------------------------------------------------------------------------

    @Test
    void redeployingTheSameDocumentKeepsTheVersionAndAChangeAddsOne() throws Exception {
        deploy("hola", YAML, KEY).andExpect(status().isCreated()).andExpect(jsonPath("$.version").value(1));
        deploy("hola", YAML, KEY).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.changed").value(false));
        deploy("hola", YAML.replace("name: Hola", "name: Hola de nuevo"), KEY).andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(2)).andExpect(jsonPath("$.previousVersion").value(1))
                .andExpect(jsonPath("$.changed").value(true));
    }

    @Test
    void jsonIsDeployedToo() throws Exception {
        var json = """
                {"name":"Hola","steps":[{"id":"start","type":"START","name":"Start"},
                  {"id":"end","type":"END","name":"End","preconditionStepId":"start"}]}""";
        mvc.perform(put("/workflow/api/definitions/hola").contentType(MediaType.APPLICATION_JSON).content(json)
                .header("X-Api-Key", KEY)).andExpect(status().isCreated());
    }

    @Test
    void anInvalidDocumentIs400WithItsProblems() throws Exception {
        deploy("hola", YAML.replace("type: END", "type: FINISH"), KEY).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems").isArray());
        deploy("hola", YAML + "retires: 3\n", KEY).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.problems[0]").value(containsString("retires")));
        deploy("hola", "not: [a workflow", KEY).andExpect(status().isBadRequest());
        deploy("hola", "name: Sin pasos\n", KEY).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("name and steps")));
        assertThat(rows).isEmpty();
    }

    @Test
    void aDocumentDeclaringAnotherIdIsRefused() throws Exception {
        deploy("hola", "id: adios\n" + YAML, KEY).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value(containsString("adios")));
        deploy("hola", "id: hola\n" + YAML, KEY).andExpect(status().isCreated());
    }

    @Test
    void anInvalidIdIsRefused() throws Exception {
        deploy("-hola", YAML, KEY).andExpect(status().isBadRequest());
    }

    @Test
    void aDefinitionADirectoryOrGitSourceManagesIsAConflict() throws Exception {
        registry.replace("workflow", "https://git.example.com/acme/flows.git", Set.of("hola"));
        deploy("hola", YAML, KEY).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("git.example.com")));
        assertThat(rows).isEmpty();
    }

    @Test
    void deployedDefinitionsAreRecordedUnderTheirOwnSource() throws Exception {
        deploy("hola", YAML, KEY).andExpect(status().isCreated());
        assertThat(registry.idsFor("workflow", DefinitionDeploymentService.SOURCE)).containsExactly("hola");
        assertThat(registry.sourcesHolding("workflow", "hola")).containsExactly(DefinitionDeploymentService.SOURCE);
    }

    @Test
    void archivingADeployedDefinitionAndDeployingItAgainBringsItBack() throws Exception {
        deploy("hola", YAML, KEY).andExpect(status().isCreated());
        mvc.perform(delete("/workflow/api/definitions/hola").header("X-Api-Key", KEY)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ARCHIVED"));
        assertThat(rows.get("hola").runtimeStatus()).isEqualTo(WorkflowStatus.ARCHIVED);
        assertThat(registry.idsFor("workflow", DefinitionDeploymentService.SOURCE)).isEmpty();
        deploy("hola", YAML, KEY).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        assertThat(rows.get("hola").runtimeStatus()).isEqualTo(WorkflowStatus.ACTIVE);
    }

    @Test
    void archivingNeedsTheSameCredentialsAndOnlyTouchesDeployedDefinitions() throws Exception {
        mvc.perform(delete("/workflow/api/definitions/nada").header("X-Api-Key", KEY)).andExpect(status().isNotFound());
        rows.put("imported", new WorkflowDefinition("imported", "Imported", 1, null, false, 0, false, null, 0, List.of()));
        registry.replace("workflow", "/srv/flows", Set.of("imported"));
        mvc.perform(delete("/workflow/api/definitions/imported").header("X-Api-Key", KEY)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(containsString("/srv/flows")));
        deploy("hola", YAML, KEY).andExpect(status().isCreated());
        mvc.perform(delete("/workflow/api/definitions/hola")).andExpect(status().isUnauthorized());
        assertThat(rows.get("hola").runtimeStatus()).isEqualTo(WorkflowStatus.ACTIVE);
    }

    @Test
    void keysAreComparedByName() {
        assertThat(DefinitionDeploymentController.matchingKey(Map.of("ci", KEY), KEY)).isEqualTo("ci");
        assertThat(DefinitionDeploymentController.matchingKey(Map.of("ci", KEY), KEY + "x")).isNull();
        assertThat(DefinitionDeploymentController.matchingKey(Map.of("ci", ""), "")).isNull();
        assertThat(DefinitionDeploymentController.matchingKey(Map.of(), KEY)).isNull();
    }

    @Test
    void problemsListIsPresentForValidationErrors() throws Exception {
        deploy("hola", YAML.replace("type: END", "type: FINISH"), KEY)
                .andExpect(jsonPath("$.problems", hasItem(containsString("steps"))));
    }
}
