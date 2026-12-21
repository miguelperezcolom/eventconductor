package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.EmbeddedProcessDefinitions;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import io.mateu.workflow.security.FlowAuthorizationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;

/**
 * Who may read, start or operate on the processes of a definition — the one rule every door of the engine
 * applies, whatever it serves (processes, synchronous invocations, updates, schedules, event triggers,
 * incidents, batch operations, analytics, AI usage, the MCP tools, the console):
 *
 * <ul>
 *   <li><b>namespace isolation</b> ({@code workflow.security.namespaces.enabled}): the definition's namespace
 *       must be one the caller is granted ({@link NamespaceAccess});</li>
 *   <li><b>flow authorization</b> ({@code workflow.security.flow-authorization.enabled}): the caller must hold
 *       every one of the definition's {@code requiredScopes}/{@code requiredRoles}.</li>
 * </ul>
 *
 * <p>Both are off by default, and then everything passes. A caller nobody could identify ({@code null}) holds
 * nothing: it passes only what requires nothing. The engine acting for itself
 * ({@link AuthorizationContext#SYSTEM}, by identity) passes everything — a timer, a schedule's occurrence, the
 * outbox are not somebody asking.
 *
 * <p>A service that answers about processes takes the caller and asks here: {@link #authorize} for one process
 * (or definition), {@link #visible} for a listing. One place, so that a new door cannot apply half of it.
 */
@Slf4j
@Component
public class ProcessAccess {

    private final NamespaceAccess namespaces;
    private final ObjectProvider<WorkflowDefinitionRepository> definitions;
    private final boolean flowAuthorizationEnabled;

    @Autowired
    public ProcessAccess(NamespaceAccess namespaces, ObjectProvider<WorkflowDefinitionRepository> definitions,
                         @Value("${workflow.security.flow-authorization.enabled:false}") boolean flowAuthorizationEnabled) {
        this.namespaces = namespaces == null ? NamespaceAccess.disabled() : namespaces;
        this.definitions = definitions;
        this.flowAuthorizationEnabled = flowAuthorizationEnabled;
    }

    /** For code built by hand (tests) with no Spring context: no namespace isolation, flow authorization as given. */
    public static ProcessAccess of(WorkflowDefinitionRepository definitions, boolean flowAuthorizationEnabled) {
        return of(NamespaceAccess.disabled(), definitions, flowAuthorizationEnabled);
    }

    /** For code built by hand (tests) with no Spring context. */
    public static ProcessAccess of(NamespaceAccess namespaces, WorkflowDefinitionRepository definitions,
                                   boolean flowAuthorizationEnabled) {
        return new ProcessAccess(namespaces, new ObjectProvider<>() {
            @Override public WorkflowDefinitionRepository getObject(Object... args) { return definitions; }
            @Override public WorkflowDefinitionRepository getIfAvailable() { return definitions; }
            @Override public WorkflowDefinitionRepository getIfUnique() { return definitions; }
            @Override public WorkflowDefinitionRepository getObject() { return definitions; }
        }, flowAuthorizationEnabled);
    }

    /** Everything passes: for code built by hand (tests) that judges nobody. */
    public static ProcessAccess open() {
        return of(null, false);
    }

    /**
     * The definitions whose processes the caller may read — its namespaces and the requirements each definition
     * declares — for a listing that has to narrow its query, so that its count and its search only count what the
     * caller is shown; null when nothing narrows. Never empty: {@link ProcessListingService#NO_DEFINITION} alone
     * when none passes.
     */
    public java.util.Set<String> readableDefinitionIds(AuthorizationContext caller) {
        if (AuthorizationContext.isSystem(caller) || !enforcing()) {
            return null;
        }
        var narrowed = namespaces.narrow(null, caller, null);
        if (!flowAuthorizationEnabled) {
            return narrowed;
        }
        var readable = new java.util.LinkedHashSet<String>(narrowed != null ? narrowed : namespaces.knownDefinitionIds());
        readable.removeIf(id -> ProcessListingService.NO_DEFINITION.equals(id) || !permits(id, caller));
        return readable.isEmpty() ? java.util.Set.of(ProcessListingService.NO_DEFINITION) : readable;
    }

    public NamespaceAccess namespaces() {
        return namespaces;
    }

    public boolean flowAuthorizationEnabled() {
        return flowAuthorizationEnabled;
    }

    /** Whether anything is judged at all: with both switches off every caller passes. */
    public boolean enforcing() {
        return flowAuthorizationEnabled || namespaces.policy().enabled();
    }

    /**
     * Refuses unless the caller may read and operate on the processes of {@code definitionId}: its namespace, and
     * the requirements the definition declares now. A definition that is gone requires nothing. A child of a
     * PROCESS step's inline body ({@code <workflow>.<step>}) is judged by the workflow it is written in.
     *
     * @param what what was asked, for the refusal and the log ("cancel process 'x'")
     * @throws FlowAuthorizationDeniedException naming the missing grant
     */
    public void authorize(String definitionId, AuthorizationContext caller, String what) {
        authorize(definitionId, null, caller, what);
    }

    /**
     * {@link #authorize(String, AuthorizationContext, String)}, with the requirements read from
     * {@code requirements} — the snapshot a process runs, or a definition about to be started — instead of the
     * stored definition (null: the stored one).
     */
    public void authorize(String definitionId, WorkflowDefinition requirements, AuthorizationContext caller, String what) {
        if (definitionId == null || AuthorizationContext.isSystem(caller)) {
            return;
        }
        namespaces.refuseIfHidden(definitionId, caller, what);
        if (!flowAuthorizationEnabled) {
            return;
        }
        var definition = requirements != null ? requirements : definition(definitionId);
        if (definition == null) {
            return;
        }
        var decision = FlowAuthorizationService.authorize(caller, definition.requiredScopes(), definition.requiredRoles());
        if (!decision.allowed()) {
            log.warn("Refused to {} (workflow '{}'): caller '{}' is missing scopes {} and roles {}", what,
                    definitionId, caller == null ? null : caller.subject(),
                    decision.missingScopes(), decision.missingRoles());
            throw FlowAuthorizationDeniedException.of(what, caller == null ? null : caller.subject(),
                    decision.missingScopes(), decision.missingRoles());
        }
    }

    /**
     * Refuses unless the caller may start {@code definition}, or set up something the engine will later start for
     * it (a schedule, an event trigger, a run-now): the same two rules, read from the definition in hand — which
     * may be in no repository (a test run), so the namespace it declares is the one judged.
     *
     * @param context what is being judged, for the log (a business key, a schedule id…)
     * @throws FlowAuthorizationDeniedException naming the missing grant
     */
    public void authorizeStart(WorkflowDefinition definition, AuthorizationContext caller, String context) {
        if (definition == null || AuthorizationContext.isSystem(caller)) {
            return;
        }
        var what = "start workflow '" + definition.id() + "'";
        namespaces.refuseIfHidden(definition, caller, what);
        if (!flowAuthorizationEnabled) {
            return;
        }
        var decision = FlowAuthorizationService.authorize(caller, definition.requiredScopes(), definition.requiredRoles());
        if (!decision.allowed()) {
            log.warn("Refused to start workflow definition '{}' ({}): caller '{}' is missing scopes {} and roles {}",
                    definition.id(), context, caller == null ? null : caller.subject(),
                    decision.missingScopes(), decision.missingRoles());
            throw FlowAuthorizationDeniedException.of(what, caller == null ? null : caller.subject(),
                    decision.missingScopes(), decision.missingRoles());
        }
    }

    /** Whether {@link #authorize(String, AuthorizationContext, String)} would let the caller through. */
    public boolean permits(String definitionId, AuthorizationContext caller) {
        if (definitionId == null || AuthorizationContext.isSystem(caller) || !enforcing()) {
            return true;
        }
        if (!namespaces.mayAccess(definitionId, caller)) {
            return false;
        }
        if (!flowAuthorizationEnabled) {
            return true;
        }
        var definition = definition(definitionId);
        return definition == null || FlowAuthorizationService
                .authorize(caller, definition.requiredScopes(), definition.requiredRoles()).allowed();
    }

    /**
     * The rows of a listing the caller may see: those of the definitions {@link #permits} lets through, in order.
     * What the caller may not read one by one is left out — not refused, so a listing never says what is hidden.
     */
    public <T> List<T> visible(Collection<T> rows, Function<T, String> definitionId, AuthorizationContext caller) {
        if (AuthorizationContext.isSystem(caller) || !enforcing()) {
            return rows.stream().toList();
        }
        var decided = new HashMap<String, Boolean>();
        return rows.stream().filter(row -> {
            var id = definitionId.apply(row);
            return id == null || decided.computeIfAbsent(id, key -> permits(key, caller));
        }).toList();
    }

    private WorkflowDefinition definition(String definitionId) {
        var repository = definitions == null ? null : definitions.getIfAvailable();
        if (repository == null) {
            return null;
        }
        // A test run's document is on its process, in no repository; and it stands before a definition stored
        // under the run's id.
        var testRuns = namespaces.testRuns;
        var document = testRuns == null ? null : testRuns.of(definitionId).orElse(null);
        if (document != null) {
            return document;
        }
        // An inline child (<workflow>.<step>) is its workflow's, whatever else is stored under that id.
        var declaring = EmbeddedProcessDefinitions.ownerOf(definitionId, repository::findById).orElse(null);
        if (declaring != null) {
            return declaring;
        }
        var definition = repository.findById(definitionId).orElse(null);
        var owner = definitionId;
        while (definition == null && owner.contains(EmbeddedProcessDefinitions.SEPARATOR)) {
            owner = owner.substring(0, owner.lastIndexOf(EmbeddedProcessDefinitions.SEPARATOR));
            definition = repository.findById(owner).orElse(null);
        }
        return definition;
    }
}
