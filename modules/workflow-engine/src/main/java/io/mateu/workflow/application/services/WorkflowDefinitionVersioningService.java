package io.mateu.workflow.application.services;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.infra.out.persistence.WorkflowDefinitionVersionEntity;
import io.mateu.workflow.infra.out.persistence.WorkflowDefinitionVersionEntityRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.LinkedHashMap;

import static io.mateu.core.infra.JsonSerializer.toJson;

/**
 * Owns the engine-assigned version number and the append-only version history of a definition.
 *
 * <p>Called from the single JPA write path ({@code WorkflowDefinitionDBRepository.save}) for every
 * definition save. A new immutable version is recorded <b>only when the content changes</b>: the
 * decision is made by hashing the version-relevant content (steps + config), deliberately excluding
 * the runtime flags ({@code paused/disabled/archived}) and the {@code version} field itself. So a
 * lifecycle toggle or the git-import prune — which change only those excluded fields — produce the
 * same hash as the current head and record nothing; and re-importing an unchanged file on every boot
 * is idempotent. Only a real content change bumps the version and appends a snapshot.
 *
 * <p>JPA-only: version history is durable state, and the whole versioning feature is scoped to
 * {@code workflow.persistence=jpa}.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
@Slf4j
public class WorkflowDefinitionVersioningService {

    private final WorkflowDefinitionVersionEntityRepository versions;

    /**
     * Returns the version number the head row should carry, recording a new immutable version iff the
     * content hash differs from the latest recorded one. No-op (returns the existing version) when the
     * content is unchanged.
     */
    public int reconcile(WorkflowDefinition definition) {
        String hash = contentHash(definition);
        var latest = versions.findTopByDefinitionIdOrderByVersionDesc(definition.id());
        if (latest.isPresent() && (hash.equals(latest.get().getContentHash())
                // A head recorded before the hash was normalized (see contentHash) is matched by the
                // hash of the definition as given, so upgrading does not mint a version of unchanged
                // content either.
                || legacyContentHash(definition).equals(latest.get().getContentHash())
                || recordedBeforeAccessWasHashed(definition, latest.get()))) {
            return latest.get().getVersion();
        }
        int next = latest.map(v -> v.getVersion() + 1).orElse(1);
        var stamped = definition.withVersion(next);
        try {
            versions.save(new WorkflowDefinitionVersionEntity(
                    definition.id() + ":" + next,
                    definition.id(),
                    next,
                    definition.name(),
                    toJson(stamped),
                    hash,
                    EngineClock.now()));
            log.info("Recorded workflow definition '{}' version {} (content changed)", definition.id(), next);
            return next;
        } catch (DataIntegrityViolationException race) {
            // Another writer recorded this version first (concurrent boot/import): adopt its number.
            return versions.findTopByDefinitionIdOrderByVersionDesc(definition.id())
                    .map(WorkflowDefinitionVersionEntity::getVersion)
                    .orElse(next);
        }
    }

    /**
     * SHA-256 of a canonical projection of the version-relevant content. Steps are sorted by id and
     * the fields are written in a fixed order so the same content always hashes the same, regardless
     * of step declaration order or map iteration order — otherwise a re-import would spuriously bump.
     * Excludes {@code version} and the runtime flags by construction.
     *
     * <p>Normalized so the source a definition came from does not show in its hash: every step is
     * stamped with the definition's id, as the head row stores it. The classpath import stamps the
     * steps and the directory / Git import does not, so the same file imported from the classpath
     * and then from Git used to hash twice and record v2 with identical content.
     */
    String contentHash(WorkflowDefinition d) {
        return contentHash(d, true);
    }

    /** The hash as it was computed before the steps were normalized: the steps as given. */
    String legacyContentHash(WorkflowDefinition d) {
        return contentHash(d, false, true);
    }

    /**
     * Whether {@code latest} is this very content, recorded before {@code requiredScopes}, {@code requiredRoles}
     * and {@code maxSteps} were part of the hash: its hash is the one this definition had then, and its
     * snapshot — which always carried the three — says the same as the definition does now. So upgrading does
     * not mint a version of every restricted definition, while changing a requirement still does.
     */
    private boolean recordedBeforeAccessWasHashed(WorkflowDefinition definition, WorkflowDefinitionVersionEntity latest) {
        var recorded = latest.getContentHash();
        if (!contentHash(definition, true, false).equals(recorded) && !contentHash(definition, false, false).equals(recorded)) {
            return false;
        }
        try {
            var snapshot = io.mateu.core.infra.JsonSerializer.pojoFromJson(latest.getSnapshotJson(), WorkflowDefinition.class);
            return sorted(snapshot.requiredScopes()).equals(sorted(definition.requiredScopes()))
                    && sorted(snapshot.requiredRoles()).equals(sorted(definition.requiredRoles()))
                    && snapshot.maxSteps() == definition.maxSteps();
        } catch (RuntimeException unreadable) {
            return false;
        }
    }

    private static java.util.List<String> sorted(java.util.List<String> grants) {
        return grants == null ? java.util.List.of() : grants.stream().sorted().toList();
    }

    private String contentHash(WorkflowDefinition d, boolean normalizeSteps) {
        return contentHash(d, normalizeSteps, true);
    }

    private String contentHash(WorkflowDefinition d, boolean normalizeSteps, boolean withAccess) {
        var canonical = new LinkedHashMap<String, Object>();
        canonical.put("name", d.name());
        canonical.put("description", d.description());
        canonical.put("cronExpression", d.cronExpression());
        canonical.put("limitConcurrentExecutions", d.limitConcurrentExecutions());
        canonical.put("maxConcurrentExecutions", d.maxConcurrentExecutions());
        canonical.put("enqueueOnLimit", d.enqueueOnLimit());
        // Process-level serialization is version-relevant: turning it on, off, or changing its key
        // changes how instances run, so it must mint a new version. Step-level LOCK/UNLOCK fields
        // ride along inside the serialized steps above.
        canonical.put("processLock", d.processLock() == null ? null
                : io.mateu.core.infra.JsonSerializer.toJson(d.processLock()));
        // Whether and how instances can be invoked synchronously changes what a caller gets back
        // (when a failure answers, whether a busy lock refuses), so it mints a new version too. The
        // REPLY steps' own fields ride inside the serialized steps.
        canonical.put("syncInvocation", d.syncInvocation() == null ? null
                : io.mateu.core.infra.JsonSerializer.toJson(d.syncInvocation()));
        // Scheduled starts sit beside cronExpression, which is in the hash. Only written when present,
        // so a definition that declares none hashes exactly as it did before the field existed and a
        // re-import after the upgrade does not mint a version of every workflow.
        if (d.schedules() != null) {
            canonical.put("schedules", io.mateu.core.infra.JsonSerializer.toJson(d.schedules()));
        }
        // Event triggers likewise: what starts the workflow is part of it, and only written when present.
        if (d.triggers() != null) {
            canonical.put("triggers", io.mateu.core.infra.JsonSerializer.toJson(d.triggers()));
        }
        // Search attributes too: a process evaluates the attributes of the version it runs (they ride in
        // its definition snapshot), so a version must say which ones its processes are indexed by — the
        // definition shown as vN is then exactly what vN's processes can be searched by. Only written
        // when present, so a definition without them hashes as before and an upgrade mints nothing.
        if (d.searchAttributes() != null) {
            canonical.put("searchAttributes", io.mateu.core.infra.JsonSerializer.toJson(d.searchAttributes()));
        }
        // Sensitive variables too: they decide how a process of this version is stored and transported
        // (sealed or in clear), they ride in its definition snapshot, and an operator reading vN must see
        // exactly what vN's processes protect. Turning protection on is therefore a new version — older
        // processes keep the policy they started with. Only written when present, so a definition without
        // them hashes as before; a step's sensitiveOutputs rides inside the serialized steps below.
        if (d.sensitiveVariables() != null) {
            canonical.put("sensitiveVariables", io.mateu.core.infra.JsonSerializer.toJson(d.sensitiveVariables()));
        }
        // Updates likewise: a process accepts the updates of the version it runs (they ride in its
        // snapshot), so what it accepts is part of the version. Only written when present, so a
        // definition without them hashes as before and an upgrade mints nothing.
        if (d.updates() != null) {
            canonical.put("updates", io.mateu.core.infra.JsonSerializer.toJson(d.updates()));
        }
        // Flow control and the business-key policy (2.33) decide what a start does, as the triggers do;
        // only written when present, so a definition without them hashes as before.
        if (d.startPolicy() != null) {
            canonical.put("startPolicy", io.mateu.core.infra.JsonSerializer.toJson(d.startPolicy()));
        }
        if (d.businessKeyPolicy() != null) {
            canonical.put("businessKeyPolicy", d.businessKeyPolicy());
        }
        // Step groups decide how a failure in a part of the flow is handled (compensated and routed on, with
        // their own timeout), so they are part of the version; only written when present, as above.
        if (d.groups() != null) {
            canonical.put("groups", io.mateu.core.infra.JsonSerializer.toJson(d.groups()));
        }
        // Who sees its processes and tasks, so part of the version; only written when present, as above.
        if (d.namespace() != null) {
            canonical.put("namespace", d.namespace());
        }
        // Who may start a process of it, and how many step executions one may hold: a version is what a
        // running process is held to and what an operator reads as "vN", so a definition that only tightened
        // (or opened) its requirements must not keep the version of the one before. Sorted — a caller needs
        // all of them, in no order — and only written when present, so a definition without them hashes as
        // before; one recorded with them before they were hashed is matched by recordedBeforeAccessWasHashed.
        if (withAccess) {
            if (!sorted(d.requiredScopes()).isEmpty()) {
                canonical.put("requiredScopes", sorted(d.requiredScopes()));
            }
            if (!sorted(d.requiredRoles()).isEmpty()) {
                canonical.put("requiredRoles", sorted(d.requiredRoles()));
            }
            if (d.maxSteps() != 0) {
                canonical.put("maxSteps", d.maxSteps());
            }
        }
        canonical.put("defaultMaxStepExecutions", d.defaultMaxStepExecutions());
        canonical.put("steps", d.steps().stream()
                .map(step -> normalizeSteps ? step.withWorkflowDefinitionId(d.id()) : step)
                .sorted(Comparator.comparing(Step::id, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(io.mateu.core.infra.JsonSerializer::toJson)
                .toList());
        // `layout` is deliberately absent, and this list is exhaustive rather than a subset of the
        // record by accident. A version is a thing an operator can roll a running process back to;
        // dragging a node on the diagram changes nothing a process could run differently, so it must
        // not mint one. Tidying the two lists into agreement would make every re-arrangement a new
        // version of the workflow.
        // `tags` and `retention` are absent for the same reason: they say how the console groups a
        // workflow and how long its finished processes are kept, nothing a process runs differently.
        // A retention change must not mint a version — and the purge reads the current definition's
        // retention for every process anyway, whatever version it ran.
        return sha256(toJson(canonical));
    }

    private static String sha256(String s) {
        try {
            var digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            var hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // SHA-256 is guaranteed present on every JVM
        }
    }
}
