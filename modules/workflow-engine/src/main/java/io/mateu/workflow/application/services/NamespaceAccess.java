package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.EmbeddedProcessDefinitions;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import io.mateu.workflow.security.NamespacePolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Namespaces as the engine applies them. A process is in the namespace of its definition, and so are its human
 * tasks. A caller sees a namespace when {@link NamespacePolicy} says so (role or scope {@code namespace:<name>},
 * with {@code workflow.security.namespaces.enabled}). Every read and operation on a process goes through
 * {@link #refuseIfHidden}, and every listing through {@link #narrow}.
 */
@Slf4j
@Component
public class NamespaceAccess {

    private final NamespacePolicy policy;
    private final ObjectProvider<WorkflowDefinitionRepository> definitions;

    /** The documents of test runs, which are in no repository; absent in hand-built instances. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    TestRunDocuments testRuns;

    /**
     * The namespace of a test run whose document can no longer be read (its process was purged, or is another
     * shard's). Nobody is granted it by name — it is no valid name — so only who sees everything sees the run.
     */
    static final String UNKNOWN_TEST_RUN = "~unknown test run~";

    public NamespaceAccess(@Value("${workflow.security.namespaces.enabled:false}") boolean enabled,
                           ObjectProvider<WorkflowDefinitionRepository> definitions) {
        this.policy = new NamespacePolicy(enabled);
        this.definitions = definitions;
    }

    public NamespacePolicy policy() {
        return policy;
    }

    /**
     * The namespace of a definition's processes, or null when it has none or is unknown. A child of an inline
     * PROCESS body runs as {@code <workflow>.<step>}, which no repository holds: it is in its workflow's namespace.
     */
    public String namespaceOf(String definitionId) {
        if (testRuns != null && io.mateu.workflow.domain.aggregates.TestRunIds.isTestRun(definitionId)) {
            // Its document first: a definition stored under a run's id does not stand in for it.
            var document = testRuns.of(definitionId);
            return document.isPresent() ? document.get().namespace()
                    : definition(definitionId).map(WorkflowDefinition::namespace).orElse(UNKNOWN_TEST_RUN);
        }
        return definition(definitionId).map(WorkflowDefinition::namespace).orElse(null);
    }

    /** Whether the caller may see, and so act on, the processes of this definition. */
    public boolean mayAccess(String definitionId, AuthorizationContext caller) {
        return !policy.enabled() || policy.canSee(caller, namespaceOf(definitionId));
    }

    /** A sender nobody could identify: it holds nothing, so it reaches only what has no namespace. */
    private static final AuthorizationContext UNIDENTIFIED = new AuthorizationContext(null, List.of(), List.of());

    /**
     * Who a door (the REST API, the MCP tool) stamps on a message it takes in, for correlation to judge: null
     * with isolation off — nobody is judged, a message completes whatever waits for it, as always — otherwise the
     * caller, or a sender that holds nothing when the door could not identify one (an api-key, an anonymous
     * deployment), which then reaches only the processes with no namespace.
     */
    public AuthorizationContext senderOf(AuthorizationContext caller) {
        if (!policy.enabled()) return null;
        return caller == null ? UNIDENTIFIED : caller;
    }

    /** @throws FlowAuthorizationDeniedException when the definition's namespace is not one the caller sees */
    public void refuseIfHidden(String definitionId, AuthorizationContext caller, String what) {
        if (!policy.enabled()) return;
        var namespace = namespaceOf(definitionId);
        if (policy.canSee(caller, namespace)) return;
        log.warn("Refused to {}: caller '{}' is not granted namespace '{}'", what,
                caller == null ? null : caller.subject(), namespace);
        throw FlowAuthorizationDeniedException.of(what, caller == null ? null : caller.subject(),
                List.of(), List.of(NamespacePolicy.GRANT_PREFIX + namespace));
    }

    /**
     * {@link #refuseIfHidden(String, AuthorizationContext, String)} for a definition in hand — one about to be
     * started, which may be in no repository (a test run): the namespace it declares is the one judged.
     */
    public void refuseIfHidden(WorkflowDefinition definition, AuthorizationContext caller, String what) {
        if (!policy.enabled() || definition == null) return;
        // A test run's document says it all: its id is new, and there is nothing to look up under it yet.
        var namespace = definition.namespace() != null
                || io.mateu.workflow.domain.aggregates.TestRunIds.isTestRun(definition.id())
                ? definition.namespace() : namespaceOf(definition.id());
        if (policy.canSee(caller, namespace)) return;
        log.warn("Refused to {}: caller '{}' is not granted namespace '{}'", what,
                caller == null ? null : caller.subject(), namespace);
        throw FlowAuthorizationDeniedException.of(what, caller == null ? null : caller.subject(),
                List.of(), List.of(NamespacePolicy.GRANT_PREFIX + namespace));
    }

    /**
     * The definition ids a listing is narrowed to, for the caller and an optional namespace filter ({@code "-"}: no
     * namespace): {@code definitionIds} as given when nothing narrows, otherwise the ones that pass (intersected with
     * {@code definitionIds} when that was set already), or {@link ProcessListingService#NO_DEFINITION} alone when
     * none does.
     */
    public Set<String> narrow(Set<String> definitionIds, AuthorizationContext caller, String namespace) {
        var requested = NamespacePolicy.normalise(namespace);
        if (requested == null && policy.visibleNamespaces(caller).isEmpty()) {
            return definitionIds;
        }
        var repository = definitions.getIfAvailable();
        var passing = new LinkedHashSet<String>();
        if (repository != null) {
            // With the ones their inline bodies become: a child's process carries an id no repository holds.
            for (var definition : EmbeddedProcessDefinitions.withEmbedded(repository.findAll())) {
                if (policy.matches(caller, definition.namespace(), requested)) passing.add(definition.id());
            }
        }
        if (testRuns != null) {
            for (var id : testRuns.recentDefinitionIds()) {
                if (policy.matches(caller, namespaceOf(id), requested)) passing.add(id);
                else passing.remove(id);
            }
        }
        if (definitionIds != null && !definitionIds.isEmpty()) passing.retainAll(definitionIds);
        return passing.isEmpty() ? Set.of(ProcessListingService.NO_DEFINITION) : passing;
    }

    /** Every definition id a process can carry here: the stored ones, what their inline bodies become, recent test runs. */
    public Set<String> knownDefinitionIds() {
        var repository = definitions.getIfAvailable();
        var known = new LinkedHashSet<String>();
        if (repository != null) {
            EmbeddedProcessDefinitions.withEmbedded(repository.findAll()).forEach(definition -> known.add(definition.id()));
        }
        if (testRuns != null) {
            known.addAll(testRuns.recentDefinitionIds());
        }
        return known;
    }

    /** Whether a definition passes the caller's visibility and an optional namespace filter — for definition lists. */
    public boolean lists(WorkflowDefinition definition, AuthorizationContext caller, String namespace) {
        return policy.matches(caller, definition.namespace(), namespace);
    }

    /** The namespaces the definitions declare, sorted — for a filter's choices. */
    public List<String> namespaces(AuthorizationContext caller) {
        var repository = definitions.getIfAvailable();
        if (repository == null) return List.of();
        return repository.findAll().stream().map(WorkflowDefinition::namespace)
                .filter(ns -> ns != null && policy.canSee(caller, ns)).distinct().sorted().toList();
    }

    private Optional<WorkflowDefinition> definition(String definitionId) {
        var repository = definitions.getIfAvailable();
        if (repository == null || definitionId == null) return Optional.empty();
        // An inline child (<workflow>.<step>) is its workflow's, whatever else is stored under that id.
        var declaring = EmbeddedProcessDefinitions.ownerOf(definitionId, repository::findById);
        if (declaring.isPresent()) return declaring;
        var definition = repository.findById(definitionId);
        var owner = definitionId;
        while (definition.isEmpty() && owner.contains(EmbeddedProcessDefinitions.SEPARATOR)) {
            owner = owner.substring(0, owner.lastIndexOf(EmbeddedProcessDefinitions.SEPARATOR));
            definition = repository.findById(owner);
        }
        return definition;
    }

    /** Off: for code built by hand (tests) with no Spring context. */
    public static NamespaceAccess disabled() {
        return new NamespaceAccess(false, new ObjectProvider<>() {
            @Override public WorkflowDefinitionRepository getObject(Object... args) { return null; }
            @Override public WorkflowDefinitionRepository getIfAvailable() { return null; }
            @Override public WorkflowDefinitionRepository getIfUnique() { return null; }
            @Override public WorkflowDefinitionRepository getObject() { return null; }
        });
    }
}
