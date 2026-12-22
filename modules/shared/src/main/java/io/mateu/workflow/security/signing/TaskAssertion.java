package io.mateu.workflow.security.signing;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * The engine's word that a task is real (design/security-context.md, phase 3): a compact JWS the engine signs on
 * every {@link TaskExecutionRequested} it dispatches, whatever the transport, and that a worker verifies against
 * the engine's JWKS ({@code /workflow/.well-known/jwks.json}) before it runs anything. It binds the task — its id
 * ({@code sub}), process, step, definition, attempt, who it runs for and a digest of the whole task — to the
 * workers it is for ({@code aud}: the task's topic), for a short while ({@code exp}), once ({@code jti}).
 */
public final class TaskAssertion {

    public static final String TYPE = "ec-task+jwt";
    public static final String PROCESS = "ec_proc";
    public static final String STEP = "ec_step";
    public static final String WORKFLOW = "ec_wf";
    public static final String ATTEMPT = "ec_att";
    public static final String INITIATOR = "ec_init";
    public static final String DIGEST = "ec_dig";

    private TaskAssertion() {
    }

    /**
     * What the digest covers: the fields every transport hands a worker unchanged — the task's id, process,
     * definition, step, task id, attempt, variables (as the worker receives them: sealed ones sealed), initiator and
     * initiator token.
     * Not its priority, namespace or trace, which some transports do not carry.
     */
    public static String digestOf(TaskExecutionRequested task) {
        var bound = new java.util.LinkedHashMap<String, Object>();
        bound.put("id", task.taskExecutionId());
        bound.put("processId", task.processId());
        bound.put("workflowDefinitionId", task.workflowDefinitionId());
        bound.put("stepId", task.stepId());
        bound.put("taskId", task.taskId());
        bound.put("attempt", task.attempt());
        var variables = new java.util.ArrayList<Object>();
        if (task.variables() != null) {
            task.variables().stream().sorted(java.util.Comparator.comparing(v -> String.valueOf(v.name())))
                    .forEach(v -> variables.add(java.util.Arrays.asList(v.name(), v.value())));
        }
        bound.put("variables", variables);
        bound.put("initiator", task.initiator() == null ? null : SignedEnvelope.toClaim(task.initiator()));
        bound.put("initiatorToken", task.initiatorToken());
        return CanonicalDigest.of(bound);
    }

    public static String sign(SigningKeys keys, String issuer, String audience, TaskExecutionRequested task,
                              Duration ttl) {
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(task.taskExecutionId())
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plus(ttl)))
                .jwtID(UUID.randomUUID().toString())
                .claim(PROCESS, task.processId())
                .claim(STEP, task.stepId())
                .claim(WORKFLOW, task.workflowDefinitionId())
                .claim(ATTEMPT, task.attempt())
                .claim(DIGEST, digestOf(task));
        if (audience != null && !audience.isBlank()) claims.audience(audience);
        if (task.initiator() != null) claims.claim(INITIATOR, SignedEnvelope.toClaim(task.initiator()));
        try {
            var jwt = new SignedJWT(new JWSHeader.Builder(keys.algorithm()).keyID(keys.current().getKeyID())
                    .type(new JOSEObjectType(TYPE)).build(), claims.build());
            jwt.sign(keys.signer());
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot sign a task assertion", e);
        }
    }
}
