package io.mateu.workflow.application.deployment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.DefinitionFileFormat;
import io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.aggregates.WorkflowStatus;
import io.mateu.workflow.webhook.ImportedDefinitionsRegistry;
import io.mateu.workflow.webhook.UrlSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.regex.Pattern;

/**
 * Publishes a workflow definition sent over HTTP — the deployment API's use case.
 *
 * <p><b>Same pipeline as a file.</b> The document goes through
 * {@link ImportWorkflowDefinitionsFromDirectoryUseCase#importDocument}: the validation, the binding, the
 * task-contract pinning, the connector expansion and the versioning (a new version only when the content
 * changed) are those of a directory or git import, so "deployed" and "imported" never mean two things.
 *
 * <p><b>How it coexists with directory and git imports.</b> Deployed definitions are recorded in the
 * provenance registry under their own source, {@value #SOURCE}, which no directory or git import prunes:
 * removing a file from a repository never archives a definition someone deployed. The reverse is refused
 * rather than raced: a definition a directory or git source holds is managed there, and deploying over it
 * is a conflict (409) — otherwise the next import would silently put the file's version back. Archiving
 * ({@link #archive}) only touches definitions this API deployed, and a deployed definition that is
 * archived comes back into service when it is deployed again, as a file that returns does (#750).
 */
@Service
@Slf4j
public class DefinitionDeploymentService {

    /** The provenance-registry source of every definition deployed over HTTP. */
    public static final String SOURCE = "deployment-api";
    static final String NAMESPACE = "workflow";

    /** What an id may look like: what a file name or a URL path segment can carry without escaping. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,199}");

    private static final YAMLMapper YAML = new YAMLMapper();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ImportWorkflowDefinitionsFromDirectoryUseCase importer;
    private final WorkflowDefinitionRepository definitions;
    private final ImportedDefinitionsRegistry registry;

    public DefinitionDeploymentService(ImportWorkflowDefinitionsFromDirectoryUseCase importer,
                                       WorkflowDefinitionRepository definitions,
                                       ImportedDefinitionsRegistry registry) {
        this.importer = importer;
        this.definitions = definitions;
        this.registry = registry;
    }

    /** The outcome of a deployment, as the API returns it. */
    public record Deployed(String id, String name, int version, Integer previousVersion, boolean created,
                           boolean changed, String status) {}

    /** The outcome of archiving a deployed definition. */
    public record Archived(String id, String name, int version, String status) {}

    /** The definition is managed elsewhere, or was not deployed here: 409. */
    public static class Conflict extends RuntimeException {
        public Conflict(String message) { super(message); }
    }

    /** No such definition: 404. */
    public static class NotFound extends RuntimeException {
        public NotFound(String message) { super(message); }
    }

    /**
     * Deploys {@code document} — the text of a {@code .ec}/{@code .ec.yaml}/{@code .json} definition, as
     * written — as definition {@code id}.
     *
     * @param id       the id it is deployed as; a document that declares another id is refused
     * @param document YAML or JSON
     * @param deployer who deployed it, for the audit log (a user, a token's subject, an API key's name)
     * @throws IllegalArgumentException the document is not a valid workflow definition (400)
     * @throws Conflict                 a directory or git source manages this id (409)
     */
    public synchronized Deployed deploy(String id, String document, String deployer) {
        return deploy(id, document, deployer, io.mateu.workflow.security.AuthorizationContext.SYSTEM);
    }

    /**
     * {@link #deploy(String, String, String)} for a caller judged by namespace (isolation on): they must be
     * granted the namespace the document declares and the one the definition it replaces is in. A deployment
     * API key is not somebody with grants — the door passes {@link io.mateu.workflow.security.AuthorizationContext#SYSTEM} for it.
     *
     * @throws io.mateu.workflow.security.FlowAuthorizationDeniedException the caller is not granted the namespace (403)
     */
    public synchronized Deployed deploy(String id, String document, String deployer, io.mateu.workflow.security.AuthorizationContext caller) {
        checkId(id);
        if (document == null || document.isBlank()) throw new IllegalArgumentException("The request body is empty: send the definition's YAML or JSON.");
        JsonNode node = parse(document);
        if (!node.isObject() || !node.has("name") || !node.has("steps"))
            throw new IllegalArgumentException("Not a workflow definition: it needs at least name and steps.");
        String declared = node.path("id").isTextual() ? node.path("id").asText().trim() : "";
        if (!declared.isEmpty() && !declared.equals(id))
            throw new IllegalArgumentException("The document declares id '" + declared + "' but was deployed as '" + id
                    + "'. Deploy it as '" + declared + "', or change the id in the document.");

        var declaring = io.mateu.workflow.domain.services.EmbeddedProcessDefinitions.ownerOf(id, definitions::findById);
        if (declaring.isPresent())
            throw new Conflict("'" + id + "' is the id the inline body of a PROCESS step of workflow '"
                    + declaring.get().id() + "' runs under: deploy this definition under another id.");
        refuseOutsideNamespaces(id, node.path("namespace").isTextual() ? node.path("namespace").asText() : null, caller,
                "deploy workflow definition '" + id + "'");
        var owners = new LinkedHashSet<>(registry.sourcesHolding(NAMESPACE, id));
        owners.remove(SOURCE);
        if (!owners.isEmpty())
            throw new Conflict("Definition '" + id + "' is managed by " + describe(owners)
                    + ": change it there. A deployment would be overwritten by that source's next import.");

        var heldBefore = registry.idsFor(NAMESPACE, SOURCE);
        var before = definitions.findById(id);
        Integer previousVersion = before.map(WorkflowDefinition::version).orElse(null);

        WorkflowDefinition saved = importer.importDocument(node, "deployment of " + id, () -> id);
        if (!heldBefore.contains(id) && saved.runtimeStatus() == WorkflowStatus.ARCHIVED) {
            // Archived through this API (or before it was deployed here): deploying it again is the say-so
            // to run it, as a file that comes back is. What the document itself declares stays a floor.
            definitions.save(saved.withArchived(false));
            saved = definitions.findById(id).orElse(saved);
        }
        var held = new LinkedHashSet<>(heldBefore);
        held.add(id);
        registry.replace(NAMESPACE, SOURCE, held);

        boolean changed = previousVersion == null || previousVersion != saved.version();
        log.info("AUDIT deployment: '{}' deployed workflow definition '{}' (id={}, version {}{}{})", deployer,
                saved.name(), id, saved.version(), previousVersion == null ? ", new" : ", was " + previousVersion,
                changed ? "" : ", unchanged");
        return new Deployed(id, saved.name(), saved.version(), previousVersion, before.isEmpty(), changed,
                saved.status().name());
    }

    /**
     * Archives a definition this API deployed (reversible: deploying it again brings it back). Running
     * processes carry on; no new ones start.
     *
     * @throws NotFound no definition has this id (404)
     * @throws Conflict it exists but was not deployed through this API (409)
     */
    public synchronized Archived archive(String id, String deployer) {
        return archive(id, deployer, io.mateu.workflow.security.AuthorizationContext.SYSTEM);
    }

    /** {@link #archive(String, String)} for a caller judged by namespace: the definition's must be one they are granted. */
    public synchronized Archived archive(String id, String deployer, io.mateu.workflow.security.AuthorizationContext caller) {
        checkId(id);
        refuseOutsideNamespaces(id, null, caller, "archive workflow definition '" + id + "'");
        var held = new LinkedHashSet<>(registry.idsFor(NAMESPACE, SOURCE));
        var existing = definitions.findById(id).orElseThrow(() -> new NotFound("No workflow definition '" + id + "'."));
        if (!held.contains(id)) {
            var owners = registry.sourcesHolding(NAMESPACE, id);
            throw new Conflict("Definition '" + id + "' was not deployed through this API"
                    + (owners.isEmpty() ? "" : ": it is managed by " + describe(owners))
                    + ". Only deployed definitions can be archived here.");
        }
        if (existing.runtimeStatus() != WorkflowStatus.ARCHIVED) definitions.save(existing.withArchived(true));
        held.remove(id);
        registry.replace(NAMESPACE, SOURCE, held);
        var archived = definitions.findById(id).orElse(existing);
        log.info("AUDIT deployment: '{}' archived workflow definition '{}' (id={}, version {})", deployer,
                archived.name(), id, archived.version());
        return new Archived(id, archived.name(), archived.version(), archived.status().name());
    }

    /** Namespace isolation (workflow.security.namespaces.enabled); absent in hand-built instances (tests): off. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.NamespaceAccess namespaces;

    /**
     * With isolation on: the namespace definition {@code id} is in now, and the one it is about to declare, must
     * both be the caller's — or deploying would be a way to take over, or plant, a workflow of another namespace.
     */
    private void refuseOutsideNamespaces(String id, String declared, io.mateu.workflow.security.AuthorizationContext caller, String what) {
        if (namespaces == null || !namespaces.policy().enabled()) return;
        var existing = definitions.findById(id).map(WorkflowDefinition::namespace).orElse(null);
        for (var namespace : java.util.Arrays.asList(existing, declared)) {
            if (namespaces.policy().canSee(caller, namespace)) continue;
            throw io.mateu.workflow.security.FlowAuthorizationDeniedException.of(what, caller == null ? null : caller.subject(),
                    java.util.List.of(), java.util.List.of(io.mateu.workflow.security.NamespacePolicy.GRANT_PREFIX
                            + io.mateu.workflow.security.NamespacePolicy.normalise(namespace)));
        }
    }

    static void checkId(String id) {
        if (id == null || !ID.matcher(id).matches())
            throw new IllegalArgumentException("Invalid definition id: letters, digits, '.', '_' and '-', starting with a letter or digit, at most 200.");
    }

    private static JsonNode parse(String document) {
        byte[] bytes = document.getBytes(StandardCharsets.UTF_8);
        try {
            // Sniffed as a .ec file is: JSON when it looks like JSON, YAML otherwise.
            return DefinitionFileFormat.isYaml("deployment" + DefinitionFileFormat.EC_EXTENSION, bytes)
                    ? YAML.readTree(bytes) : JSON.readTree(bytes);
        } catch (IOException e) {
            throw new IllegalArgumentException("The definition is not valid YAML or JSON: " + e.getMessage(), e);
        }
    }

    private static String describe(java.util.Set<String> sources) {
        return String.join(", ", sources.stream().map(UrlSanitizer::sanitize).toList());
    }
}
