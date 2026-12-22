package io.mateu.workflow.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import io.mateu.workflow.analysis.DefinitionSchemas;
import org.apache.commons.jexl3.JexlBuilder;
import org.apache.commons.jexl3.JexlEngine;
import org.springframework.scheduling.support.CronExpression;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Validates EventConductor definition documents (already parsed to a {@link JsonNode},
 * so JSON and YAML are treated identically) against the canonical JSON schemas plus the
 * semantic checks a schema cannot express.
 *
 * <p>The three schemas are the exact files shipped by the engine modules
 * ({@code workflow-definition-schema.json}, {@code form-schema.json},
 * {@code rule-schema.json}), copied into this plugin at build time, so the plugin never
 * drifts from what the running engine enforces. The semantic layer mirrors the engine's
 * {@code checkInvariants()} / validator logic.
 */
public class SpecValidator {

    /** The kinds of definition this plugin can validate. */
    public enum Kind {
        WORKFLOW("schemas/workflow-definition-schema.json"),
        FORM("schemas/form-schema.json"),
        RULE("schemas/rule-schema.json"),
        TASK("schemas/task-contract-schema.json"),
        /** A {@code cron.yaml} / {@code cron.yml} schedule file next to the workflow definitions. */
        CRON("schemas/cron-schema.json"),
        /** An {@code events.yaml} / {@code events.yml} event-trigger file next to the workflow definitions. */
        EVENTS("schemas/events-schema.json"),
        /** A connector ({@code .ecconnector}): one HTTP API's typed operations (integration-connectors). */
        CONNECTOR("schemas/connector-schema.json");

        final String schemaResource;

        Kind(String schemaResource) {
            this.schemaResource = schemaResource;
        }
    }

    private final Schema workflowSchema;
    private final Schema formSchema;
    private final Schema ruleSchema;
    private final Schema taskSchema;
    private final Schema cronSchema;
    private final Schema eventsSchema;
    private final Schema connectorSchema;
    /**
     * The connectors an HTTP_CALL step's {@code operation} is checked against, by id and version: those on this
     * plugin's classpath ({@code connectors/**}, e.g. a connector pack added as a plugin dependency) and those
     * {@link #addConnector added} from the project.
     */
    private final Map<String, java.util.TreeMap<Integer, Map<?, ?>>> connectors = new java.util.HashMap<>();
    // parse-only engine; expressions are never evaluated during validation.
    private final JexlEngine jexl = new JexlBuilder().create();

    public SpecValidator() {
        this.workflowSchema = loadSchema(Kind.WORKFLOW.schemaResource);
        this.formSchema = loadSchema(Kind.FORM.schemaResource);
        this.ruleSchema = loadSchema(Kind.RULE.schemaResource);
        this.taskSchema = loadSchema(Kind.TASK.schemaResource);
        this.cronSchema = loadSchema(Kind.CRON.schemaResource);
        this.eventsSchema = loadSchema(Kind.EVENTS.schemaResource);
        this.connectorSchema = loadSchema(Kind.CONNECTOR.schemaResource);
        ClasspathConnectors.scan(SpecValidator.class.getClassLoader()).forEach(this::addConnector);
    }

    /**
     * Makes {@code connector} one an operation can name, when it is valid (an invalid one is reported where it
     * is validated, as a {@link Kind#CONNECTOR}). The same id and version twice: the first stays.
     */
    public void addConnector(JsonNode connector) {
        if (connector == null || !connector.isObject() || !validate(Kind.CONNECTOR, connector).isEmpty()) {
            return;
        }
        Map<?, ?> document = TEMPLATE_READER.convertValue(connector, Map.class);
        connectors.computeIfAbsent(connector.get("id").asText(), id -> new java.util.TreeMap<>())
                .putIfAbsent(connector.get("version").asInt(), document);
    }

    /** The connector an operation reference names (the latest version when it names none), or null. */
    private Map<?, ?> connector(io.mateu.workflow.analysis.ConnectorRules.Reference reference) {
        var versions = connectors.get(reference.connector());
        if (versions == null || versions.isEmpty()) {
            return null;
        }
        return reference.version() == null ? versions.lastEntry().getValue() : versions.get(reference.version());
    }

    private static Schema loadSchema(String resource) {
        try (InputStream stream = SpecValidator.class.getClassLoader().getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException("Bundled schema not found on classpath: " + resource);
            }
            return DefinitionSchemas.registry().getSchema(stream);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not load schema " + resource, e);
        }
    }

    /** Returns the list of violations for {@code document} of the given {@code kind}; empty means valid. */
    public List<String> validate(Kind kind, JsonNode document) {
        List<String> violations = new ArrayList<>();
        switch (kind) {
            case WORKFLOW -> {
                addRemovedStepTypes(document, violations);
                if (!violations.isEmpty()) {
                    // A removed step type would also read as "not in the enum" and its block as an unknown
                    // property: report only what to use instead.
                    return violations;
                }
                addSchemaViolations(workflowSchema, document, violations);
                addWorkflowSemantics(document, violations);
            }
            case FORM -> addSchemaViolations(formSchema, document, violations);
            case RULE -> {
                addSchemaViolations(ruleSchema, document, violations);
                addRuleSemantics(document, violations);
            }
            case TASK -> addSchemaViolations(taskSchema, document, violations);
            case CRON -> {
                addSchemaViolations(cronSchema, document, violations);
                addCronSemantics(document, violations);
            }
            case EVENTS -> {
                addSchemaViolations(eventsSchema, document, violations);
                addEventSemantics(document, violations);
            }
            case CONNECTOR -> {
                addSchemaViolations(connectorSchema, document, violations);
                addConnectorSemantics(document, violations);
            }
        }
        return violations;
    }

    /**
     * Returns build-time warnings for {@code document} of the given {@code kind}; empty means
     * nothing worth flagging. Warnings point at legal-but-treacherous constructs and must never
     * fail the build — violations stay the exclusive business of {@link #validate}.
     */
    public List<String> warnings(Kind kind, JsonNode document) {
        List<String> warnings = new ArrayList<>();
        if (kind == Kind.WORKFLOW) {
            addWorkflowWarnings(document, warnings);
        }
        return warnings;
    }

    /**
     * A JOIN whose direct precondition step carries a guard ({@code preconditionExpression})
     * can never fire when that guard is false — implicit completion then cancels the JOIN and
     * everything after it, silently. Legal (fail-closed dataflow) but easy to trip over.
     */
    private void addWorkflowWarnings(JsonNode wf, List<String> warnings) {
        JsonNode steps = wf.get("steps");
        if (steps == null || !steps.isArray()) {
            return;
        }
        warnings.addAll(replyAnalysis(wf).warnings());
        for (JsonNode step : steps) {
            String id = text(step, "id");
            if (id != null) {
                warnings.addAll(io.mateu.workflow.analysis.AwaitReplyRules.misplacedWaitFieldWarnings(id,
                        text(step, "type"), isSet(text(step, "messageName")),
                        isSet(text(step, "correlationExpression"))));
            }
        }
        warnings.addAll(loopAnalysis(wf).warnings());
        java.util.Map<String, JsonNode> stepsById = new java.util.HashMap<>();
        for (JsonNode step : steps) {
            String id = text(step, "id");
            if (id != null) {
                stepsById.put(id, step);
            }
        }
        for (JsonNode step : steps) {
            if (!"JOIN".equals(text(step, "type"))) {
                continue;
            }
            String id = text(step, "id");
            if (id == null) {
                continue;
            }
            for (String preconditionStepId : preconditions(step)) {
                JsonNode preconditionStep = stepsById.get(preconditionStepId);
                if (preconditionStep != null && isSet(text(preconditionStep, "preconditionExpression"))) {
                    warnings.add("JOIN '" + id + "' waits on guarded step '" + preconditionStepId
                            + "' — if its guard is false the join never fires and the flow beyond it is cancelled.");
                }
            }
        }
    }

    /** Steps whose type was removed from the engine, each with what to use instead (as the engine says it). */
    private static void addRemovedStepTypes(JsonNode wf, List<String> violations) {
        JsonNode steps = wf == null ? null : wf.get("steps");
        if (steps == null || !steps.isArray()) {
            return;
        }
        for (JsonNode step : steps) {
            io.mateu.workflow.analysis.RemovedStepTypes.violation(text(step, "id"), text(step, "type"))
                    .ifPresent(violations::add);
        }
    }

    private void addSchemaViolations(Schema schema, JsonNode document, List<String> violations) {
        schema.validate(document.toString(), InputFormat.JSON).forEach(v -> violations.add(v.getInstanceLocation() + ": " + v.getMessage()));
    }

    // --- Schedules: the engine's own ScheduleRules (definition-analysis), not a copy of them. ---

    /**
     * The entries of a cron file — a bare list, or the list under a single {@code schedules} key —
     * or an empty list when the document is neither (the schema reports that).
     */
    public static List<JsonNode> cronEntries(JsonNode document) {
        JsonNode list = document != null && document.isObject() ? document.get("schedules") : document;
        List<JsonNode> entries = new ArrayList<>();
        if (list != null && list.isArray()) {
            list.forEach(entries::add);
        }
        return entries;
    }

    /** The entries of an events file: a bare list, or the list under {@code triggers}. */
    public static List<JsonNode> eventEntries(JsonNode document) {
        JsonNode list = document != null && document.isObject() ? document.get("triggers") : document;
        List<JsonNode> entries = new ArrayList<>();
        if (list != null && list.isArray()) {
            list.forEach(entries::add);
        }
        return entries;
    }

    /** The engine's trigger rules per entry, and an id declared twice for one workflow. */
    private void addEventSemantics(JsonNode document, List<String> violations) {
        List<JsonNode> entries = eventEntries(document);
        java.util.Map<String, List<String>> idsByWorkflow = new java.util.LinkedHashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            JsonNode entry = entries.get(i);
            if (text(entry, "destination") == null || text(entry, "type") == null) {
                continue; // the schema already reports a missing or non-string destination or type
            }
            violations.addAll(io.mateu.workflow.analysis.EventTriggerRules.triggerViolations(
                    text(entry, "id"), text(entry, "destination"), text(entry, "type"), "entry " + i));
            String workflow = text(entry, "workflow");
            if (workflow != null) {
                idsByWorkflow.computeIfAbsent(workflow.trim(), w -> new ArrayList<>()).add(text(entry, "id"));
            }
        }
        idsByWorkflow.forEach((workflow, ids) -> violations.addAll(
                io.mateu.workflow.analysis.EventTriggerRules.duplicateIdViolations(ids, "workflow '" + workflow + "'")));
    }

    /**
     * Sensitive variables: the engine's own SensitiveVariableRules — the patterns, a step's sensitiveOutputs,
     * no search attribute over one, no LLM prompt reading one without llm.allowSensitiveVariables. Whether
     * the engine has an encryption key is configuration, judged when it loads the definition.
     */
    /** compensateLosers only on an XOR join, compensateAbandoned and compensate only on an END (see BranchCleanupRules). */
    private void addBranchCleanupSemantics(JsonNode wf, List<String> violations) {
        JsonNode steps = wf.get("steps");
        if (steps == null || !steps.isArray()) {
            return;
        }
        for (JsonNode step : steps) {
            JsonNode losers = step.get("compensateLosers");
            JsonNode abandoned = step.get("compensateAbandoned");
            JsonNode compensate = step.get("compensate");
            violations.addAll(io.mateu.workflow.analysis.BranchCleanupRules.stepViolations(
                    text(step, "type"), text(step, "joinType"),
                    losers != null && losers.isBoolean() ? losers.asBoolean() : null,
                    abandoned != null && abandoned.isBoolean() ? abandoned.asBoolean() : null,
                    compensate != null && compensate.isBoolean() ? compensate.asBoolean() : null,
                    "step '" + text(step, "id") + "'"));
        }
    }

    private void addSensitiveVariableSemantics(JsonNode wf, List<String> violations) {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        List<String> patterns = new ArrayList<>();
        JsonNode declared = wf.get("sensitiveVariables");
        if (declared != null && declared.isArray()) {
            List<Object> raw = new ArrayList<>();
            declared.forEach(node -> raw.add(node.isTextual() ? node.asText() : null));
            violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.violations(raw, "sensitiveVariables"));
            declared.forEach(node -> {
                if (node.isTextual()) patterns.add(node.asText());
            });
        }
        List<List<String>> stepOutputs = new ArrayList<>();
        JsonNode steps = wf.get("steps");
        if (steps != null && steps.isArray()) {
            for (JsonNode step : steps) {
                JsonNode flag = step.get("sensitiveOutputs");
                List<String> outputs = new ArrayList<>();
                JsonNode declaredOutputs = step.get("outputVariables");
                if (declaredOutputs != null && declaredOutputs.isArray()) {
                    declaredOutputs.forEach(node -> {
                        if (node.isTextual()) outputs.add(node.asText());
                    });
                }
                Boolean sensitiveOutputs = flag != null && flag.isBoolean() ? flag.asBoolean() : null;
                List<String> outputKeys = new ArrayList<>();
                JsonNode outputMapping = step.get("output");
                if (outputMapping != null && outputMapping.isObject()) {
                    outputMapping.fieldNames().forEachRemaining(outputKeys::add);
                }
                violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.stepViolations(
                        sensitiveOutputs, outputs, outputKeys, "step '" + text(step, "id") + "'"));
                if (Boolean.TRUE.equals(sensitiveOutputs)) {
                    var names = new ArrayList<>(outputs);
                    names.addAll(outputKeys);
                    stepOutputs.add(names);
                }
            }
        }
        var effective = io.mateu.workflow.analysis.SensitiveVariableRules.effectivePatterns(patterns, stepOutputs);
        if (effective.isEmpty()) {
            return;
        }
        var sensitive = io.mateu.workflow.analysis.SensitiveVariableRules.matcher(effective);
        JsonNode searchAttributes = wf.get("searchAttributes");
        if (searchAttributes != null && searchAttributes.isObject()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> attributes = mapper.convertValue(searchAttributes, LinkedHashMap.class);
            violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.searchAttributeViolations(attributes, sensitive));
        }
        violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                text(wf.get("processLock"), "key"), sensitive, "processLock.key"));
        // Flow-control and business keys (2.33) are stored in clear too.
        violations.addAll(io.mateu.workflow.analysis.FlowControlRules.sensitiveKeyViolations(
                text(wf.get("startPolicy"), "key"), sensitive, "startPolicy.key"));
        JsonNode triggers = wf.get("triggers");
        if (triggers != null && triggers.isArray()) {
            for (int i = 0; i < triggers.size(); i++) {
                JsonNode trigger = triggers.get(i);
                JsonNode mapped = trigger.get("variables");
                @SuppressWarnings("unchecked")
                Map<String, Object> variables = mapped == null || mapped.isNull() ? null
                        : mapper.convertValue(mapped, LinkedHashMap.class);
                violations.addAll(io.mateu.workflow.analysis.FlowControlRules.triggerKeyViolations(
                        text(trigger, "businessKey"), variables, sensitive, "triggers[" + i + "].businessKey"));
                violations.addAll(io.mateu.workflow.analysis.FlowControlRules.triggerKeyViolations(
                        text(trigger.get("startPolicy"), "key"), variables, sensitive, "triggers[" + i + "].startPolicy.key"));
            }
        }
        if (steps != null && steps.isArray()) {
            for (JsonNode step : steps) {
                JsonNode input = step.get("input");
                if (input != null && input.isObject()) {
                    violations.addAll(io.mateu.workflow.analysis.IoMappingRules.sensitiveViolations(
                            text(step, "id"), TEMPLATE_READER.convertValue(input, Object.class), sensitive));
                }
            }
            for (JsonNode step : steps) {
                String where = "step '" + text(step, "id") + "'";
                violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                        text(step, "correlationExpression"), sensitive, where + " correlationExpression"));
                violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                        text(step, "lockKey"), sensitive, where + " lockKey"));
                violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                        text(step.get("onEvent"), "correlationKey"), sensitive, where + " onEvent.correlationKey"));
                JsonNode awaitReply = step.get("awaitReply");
                violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                        text(awaitReply, "correlationExpression"), sensitive, where + " awaitReply.correlationExpression"));
                violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                        text(awaitReply == null ? null : awaitReply.get("onEvent"), "correlationKey"), sensitive,
                        where + " awaitReply.onEvent.correlationKey"));
                JsonNode llm = step.get("llm");
                if (llm != null && llm.isObject() && "LLM_CALL".equals(text(step, "type"))) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> llmMap = mapper.convertValue(llm, LinkedHashMap.class);
                    violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.llmViolations(
                            llmMap, sensitive, "step '" + text(step, "id") + "'"));
                }
                JsonNode agent = step.get("agent");
                if (agent != null && agent.isObject() && "AGENT".equals(text(step, "type"))) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> agentMap = mapper.convertValue(agent, LinkedHashMap.class);
                    violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.agentViolations(
                            agentMap, sensitive, "step '" + text(step, "id") + "'"));
                }
            }
        }
    }

    private void addCronSemantics(JsonNode document, List<String> violations) {
        List<JsonNode> entries = cronEntries(document);
        for (int i = 0; i < entries.size(); i++) {
            JsonNode entry = entries.get(i);
            String cron = text(entry, "cron");
            if (cron == null) {
                continue; // the schema already reports a missing or non-string cron
            }
            violations.addAll(io.mateu.workflow.analysis.ScheduleRules.violations(
                    text(entry, "id"), cron, text(entry, "zone"), "entry " + i));
            violations.addAll(io.mateu.workflow.analysis.ScheduleRules.policyViolations(
                    text(entry, "misfire"), text(entry, "misfireGrace"), text(entry, "overlap"), "entry " + i));
        }
        violations.addAll(io.mateu.workflow.analysis.ScheduleRules.duplicateIdViolations(
                entries.stream().map(entry -> text(entry, "id")).toList(), null));
    }

    // --- Workflow semantics: mirror WorkflowDefinition.checkInvariants() + cron validation. ---

    private void addWorkflowSemantics(JsonNode wf, List<String> violations) {
        JsonNode tags = wf.get("tags");
        if (tags != null && tags.isArray()) {
            List<String> values = new ArrayList<>();
            tags.forEach(t -> values.add(t.isTextual() ? t.asText() : t.toString()));
            violations.addAll(io.mateu.workflow.analysis.TagRules.violations(values, "tags"));
        }
        JsonNode retention = wf.get("retention");
        if (retention != null && retention.isTextual()) {
            violations.addAll(io.mateu.workflow.analysis.RetentionRules.violations(retention.asText(), null, "retention"));
        } else if (retention != null && retention.isObject()) {
            Map<String, String> byStatus = new LinkedHashMap<>();
            retention.fields().forEachRemaining(e -> byStatus.put(e.getKey(),
                    e.getValue().isTextual() ? e.getValue().asText() : e.getValue().toString()));
            violations.addAll(io.mateu.workflow.analysis.RetentionRules.violations(null, byStatus, "retention"));
        }
        JsonNode searchAttributes = wf.get("searchAttributes");
        if (searchAttributes != null && !searchAttributes.isNull()) {
            if (!searchAttributes.isObject()) {
                violations.add("searchAttributes: must be an object of name: \"${expression}\" or name: { value, type }");
            } else {
                @SuppressWarnings("unchecked")
                Map<String, Object> declared = new com.fasterxml.jackson.databind.ObjectMapper()
                        .convertValue(searchAttributes, LinkedHashMap.class);
                violations.addAll(io.mateu.workflow.analysis.SearchAttributeRules.violations(declared, "searchAttributes"));
            }
        }
        addSensitiveVariableSemantics(wf, violations);
        addBranchCleanupSemantics(wf, violations);
        JsonNode cron = wf.get("cronExpression");
        if (cron != null && cron.isTextual() && !cron.asText().isBlank()
                && !CronExpression.isValidExpression(cron.asText().trim())) {
            violations.add("'" + cron.asText() + "' is not a valid cron expression");
        }
        JsonNode schedules = wf.get("schedules");
        if (schedules != null && schedules.isArray()) {
            for (int i = 0; i < schedules.size(); i++) {
                String scheduleCron = text(schedules.get(i), "cron");
                if (scheduleCron != null) {
                    violations.addAll(io.mateu.workflow.analysis.ScheduleRules.violations(
                            text(schedules.get(i), "id"), scheduleCron, text(schedules.get(i), "zone"),
                            "schedules[" + i + "]"));
                }
                violations.addAll(io.mateu.workflow.analysis.ScheduleRules.policyViolations(
                        text(schedules.get(i), "misfire"), text(schedules.get(i), "misfireGrace"),
                        text(schedules.get(i), "overlap"), "schedules[" + i + "]"));
            }
            var scheduleIds = new ArrayList<String>();
            schedules.forEach(schedule -> scheduleIds.add(text(schedule, "id")));
            violations.addAll(io.mateu.workflow.analysis.ScheduleRules.duplicateIdViolations(scheduleIds, "schedules"));
        }
        // Flow control and the business-key policy (2.33): the engine's own FlowControlRules.
        JsonNode startPolicy = wf.get("startPolicy");
        if (startPolicy != null && !startPolicy.isNull()) {
            Object policy = TEMPLATE_READER.convertValue(startPolicy, Object.class);
            violations.addAll(io.mateu.workflow.analysis.FlowControlRules.startPolicyViolations(policy, "startPolicy"));
            JsonNode sync = wf.get("syncInvocation");
            violations.addAll(io.mateu.workflow.analysis.FlowControlRules.syncInvocationViolations(policy,
                    sync != null && !sync.isNull(), "startPolicy"));
        }
        JsonNode keyPolicy = wf.get("businessKeyPolicy");
        if (keyPolicy != null && !keyPolicy.isNull()) {
            violations.addAll(io.mateu.workflow.analysis.FlowControlRules.businessKeyPolicyViolations(
                    keyPolicy.isTextual() ? keyPolicy.asText() : keyPolicy.toString(), null));
        }
        // Event triggers: the engine's own EventTriggerRules, then their filter and templates.
        JsonNode triggers = wf.get("triggers");
        if (triggers != null && triggers.isArray()) {
            var triggerIds = new ArrayList<String>();
            for (int i = 0; i < triggers.size(); i++) {
                JsonNode trigger = triggers.get(i);
                String where = "triggers[" + i + "]";
                triggerIds.add(text(trigger, "id"));
                JsonNode poll = trigger.get("poll");
                if (poll != null && !poll.isNull()) {
                    // A polling trigger: the engine's own PollTriggerRules, then the templates of its poll.
                    violations.addAll(io.mateu.workflow.analysis.PollTriggerRules.violations(text(trigger, "id"),
                            text(trigger, "destination"), text(trigger, "type"),
                            poll.isObject() ? TEMPLATE_READER.convertValue(poll, Map.class) : null, where, true));
                    JsonNode pollHttp = poll.get("http");
                    if (pollHttp != null && pollHttp.isObject()) {
                        @SuppressWarnings("unchecked")
                        var pollHttpMap = (Map<String, Object>) TEMPLATE_READER.convertValue(pollHttp, Map.class);
                        if (io.mateu.workflow.analysis.HttpCallRules.isUnexpandedOperation(pollHttpMap)) {
                            var reference = io.mateu.workflow.analysis.ConnectorRules.reference(String.valueOf(pollHttpMap.get("operation")));
                            if (reference != null) {
                                violations.addAll(io.mateu.workflow.analysis.ConnectorRules.useProblems(pollHttpMap,
                                        connector(reference), where + " poll.http"));
                            }
                        }
                    }
                    checkPoll(poll, where, violations);
                } else {
                    violations.addAll(io.mateu.workflow.analysis.EventTriggerRules.triggerViolations(
                            text(trigger, "id"), text(trigger, "destination"), text(trigger, "type"), where));
                }
                checkEventReading(trigger, "businessKey", where, violations);
                JsonNode triggerPolicy = trigger.get("startPolicy");
                if (triggerPolicy != null && !triggerPolicy.isNull()) {
                    violations.addAll(io.mateu.workflow.analysis.FlowControlRules.startPolicyViolations(
                            TEMPLATE_READER.convertValue(triggerPolicy, Object.class), where + ".startPolicy"));
                }
            }
            violations.addAll(io.mateu.workflow.analysis.EventTriggerRules.duplicateIdViolations(triggerIds, "triggers"));
        }

        JsonNode steps = wf.get("steps");
        if (steps == null || !steps.isArray()) {
            return; // the schema already reports a missing/!array steps list
        }
        Set<String> ids = new HashSet<>();
        // A compensation is declared on the step it undoes and started by the rollback pipeline,
        // so it needs no way in of its own — which the reachability check below has to know.
        Set<String> compensationTargets = new HashSet<>();
        for (JsonNode step : steps) {
            String id = text(step, "id");
            if (id == null) continue;
            if (!ids.add(id)) {
                violations.add("Duplicate step id '" + id + "'.");
            }
            String compensationOfThisStep = text(step, "compensationStepId");
            if (isSet(compensationOfThisStep)) {
                compensationTargets.add(compensationOfThisStep);
            }
            // A compensation's fallback and a step group's routes are started by the engine too.
            String fallback = text(step, "onErrorStepId");
            if (isSet(fallback)) {
                compensationTargets.add(fallback);
            }
            // And a step's on-timeout branch: its onTimeoutStepId, a USER_TASK's escalateTo.
            String onTimeout = text(step, "onTimeoutStepId");
            if (isSet(onTimeout)) {
                compensationTargets.add(onTimeout);
            }
            JsonNode escalation = step.get("escalation");
            if (escalation != null && escalation.isArray()) {
                for (JsonNode entry : escalation) {
                    String escalateTo = entry.isObject() ? text(entry, "escalateTo") : null;
                    if (isSet(escalateTo)) compensationTargets.add(escalateTo);
                }
            }
        }
        JsonNode declaredGroups = wf.get("groups");
        if (declaredGroups != null && declaredGroups.isArray()) {
            for (JsonNode group : declaredGroups) {
                for (String route : new String[] {text(group, "onError"), text(group, "onTimeout")}) {
                    if (isSet(route)) compensationTargets.add(route);
                }
                retryPolicyViolations(group.get("retryPolicy"), "Group '" + text(group, "id") + "'", violations);
            }
        }
        String workflowId = text(wf, "id");
        for (JsonNode step : steps) {
            String id = text(step, "id");
            if (id == null) continue;
            String type = text(step, "type");
            List<String> preconditions = preconditions(step);
            String compensation = text(step, "compensationStepId");
            if (preconditions.contains(id)) {
                violations.add("Step '" + id + "' cannot have itself as a precondition.");
            }
            if (id.equals(compensation)) {
                violations.add("Step '" + id + "' cannot have itself as a compensation step.");
            }
            for (String precondition : preconditions) {
                if (!ids.contains(precondition)) {
                    violations.add("Step '" + id + "' references unknown precondition step '" + precondition + "'.");
                }
            }
            if (isSet(compensation) && !ids.contains(compensation)) {
                violations.add("Step '" + id + "' references unknown compensation step '" + compensation + "'.");
            }
            if ("START".equals(type) && !preconditions.isEmpty()) {
                violations.add("START step '" + id + "' cannot have preconditions.");
            }
            // Task priority and CONTINUE_AS_NEW (2.33): the engine's own FlowControlRules.
            JsonNode priority = step.get("priority");
            if (priority != null && !priority.isNull()) {
                violations.addAll(io.mateu.workflow.analysis.FlowControlRules.priorityViolations(id, type,
                        priority.isNumber() ? (Object) priority.numberValue() : priority.asText()));
            }
            JsonNode continueAsNew = step.get("continueAsNew");
            if ("CONTINUE_AS_NEW".equals(type) || (continueAsNew != null && !continueAsNew.isNull())) {
                var successors = new ArrayList<String>();
                for (JsonNode other : steps) {
                    if (text(other, "id") != null && preconditions(other).contains(id)) {
                        successors.add(text(other, "id"));
                    }
                }
                violations.addAll(io.mateu.workflow.analysis.FlowControlRules.continueAsNewViolations(id, type,
                        continueAsNew == null || continueAsNew.isNull() ? null
                                : TEMPLATE_READER.convertValue(continueAsNew, Object.class),
                        successors, has(step, "forEach") || has(step, "repeat")
                                || has(step, "loopBack")));
            }
            if (!"START".equals(type) && !"WAIT_FOR_MESSAGE".equals(type) && preconditions.isEmpty()
                    && !compensationTargets.contains(id)) {
                violations.add("Step '" + id + "' has no preconditions and is not a START, a"
                        + " WAIT_FOR_MESSAGE, another step's compensation, a compensation's fallback,"
                        + " a step group's route or another step's on-timeout branch — nothing would"
                        + " ever start it.");
            }
            JsonNode inlineBody = step.get("steps");
            boolean inline = inlineBody != null && inlineBody.isArray() && !inlineBody.isEmpty();
            if ("PROCESS".equals(type)) {
                String childWorkflowDefinitionId = text(step, "childWorkflowDefinitionId");
                if (isSet(childWorkflowDefinitionId) && inline) {
                    violations.add("Process step '" + id + "' declares both a childWorkflowDefinitionId and inline"
                            + " steps; it must declare one.");
                } else if (!isSet(childWorkflowDefinitionId) && !inline) {
                    violations.add("Process step '" + id + "' must define a childWorkflowDefinitionId or inline steps.");
                } else if (isSet(childWorkflowDefinitionId) && childWorkflowDefinitionId.equals(workflowId)) {
                    violations.add("Process step '" + id + "' cannot start this workflow itself as its child.");
                }
                if (inline) {
                    addInlineBodySemantics(workflowId, id, inlineBody, violations);
                }
            } else if (inline) {
                violations.add("Step '" + id + "' declares inline steps, which only a PROCESS step has.");
            }
            String precExpr = text(step, "preconditionExpression");
            if (isSet(precExpr)) {
                checkJexl(precExpr, "step '" + id + "' preconditionExpression", violations);
            }
            // The conditions on the links are checked too — they are the preferred place to write
            // one, and an unparseable guard there fails closed at runtime just as silently.
            JsonNode links = step.get("preconditions");
            if (links != null && links.isArray()) {
                for (JsonNode link : links) {
                    String linkExpr = text(link, "expression");
                    if (isSet(linkExpr)) {
                        checkJexl(linkExpr, "step '" + id + "' precondition on '"
                                + text(link, "stepId") + "'", violations);
                    }
                }
            }
            String corrExpr = text(step, "correlationExpression");
            if (isSet(corrExpr)) {
                checkJexl(corrExpr, "step '" + id + "' correlationExpression", violations);
            }
            String replyExpr = text(step, "replyExpression");
            if (isSet(replyExpr)) {
                checkJexl(replyExpr, "step '" + id + "' replyExpression", violations);
            }
            checkTemplate(step.get("replyTemplate"), "step '" + id + "' replyTemplate", violations);
            // TRANSFORM (set / unset): the engine's own TransformRules, then each template's expressions.
            JsonNode set = step.get("set");
            JsonNode unset = step.get("unset");
            boolean hasSet = set != null && !set.isNull();
            boolean hasUnset = unset != null && !unset.isNull();
            if ("TRANSFORM".equals(type) || hasSet || hasUnset) {
                var transformViolations = io.mateu.workflow.analysis.TransformRules.violations(id, type,
                        hasSet ? TEMPLATE_READER.convertValue(set, Object.class) : null,
                        hasUnset ? TEMPLATE_READER.convertValue(unset, Object.class) : null,
                        has(step, "forEach"));
                violations.addAll(transformViolations);
                if (transformViolations.isEmpty() && hasSet) {
                    checkTemplate(set, "step '" + id + "' set", violations);
                }
            }
            // input / output (ACTION, USER_TASK, RULE, PROCESS): the engine's own IoMappingRules, then each
            // input template and output expression.
            JsonNode stepInput = step.get("input");
            JsonNode stepOutput = step.get("output");
            boolean hasInput = stepInput != null && !stepInput.isNull();
            boolean hasOutput = stepOutput != null && !stepOutput.isNull();
            if (hasInput || hasOutput) {
                List<String> declaredOutputs = new ArrayList<>();
                JsonNode outputVariables = step.get("outputVariables");
                if (outputVariables != null && outputVariables.isArray()) {
                    outputVariables.forEach(node -> {
                        if (node.isTextual()) declaredOutputs.add(node.asText());
                    });
                }
                Object outputValue = hasOutput ? TEMPLATE_READER.convertValue(stepOutput, Object.class) : null;
                var ioViolations = io.mateu.workflow.analysis.IoMappingRules.violations(id, type,
                        hasInput ? TEMPLATE_READER.convertValue(stepInput, Object.class) : null, outputValue, declaredOutputs);
                violations.addAll(ioViolations);
                if (ioViolations.isEmpty()) {
                    if (hasInput) {
                        checkTemplate(stepInput, "step '" + id + "' input", violations);
                    }
                    io.mateu.workflow.analysis.IoMappingRules.outputExpressions(outputValue).forEach((name, expression) ->
                            checkJexl(expression, "step '" + id + "' output." + name, violations));
                }
            }
            if ("AGENT".equals(type)) {
                JsonNode agent = step.get("agent");
                if (agent != null) {
                    checkTemplate(agent.get("taskPrompt"), "step '" + id + "' agent.taskPrompt", violations);
                    checkTemplate(agent.get("input"), "step '" + id + "' agent.input", violations);
                }
            }
            if ("HTTP_CALL".equals(type)) {
                JsonNode http = step.get("http");
                @SuppressWarnings("unchecked")
                var httpMap = http == null || !http.isObject() ? null
                        : (java.util.Map<String, Object>) TEMPLATE_READER.convertValue(http, java.util.Map.class);
                violations.addAll(io.mateu.workflow.analysis.HttpCallRules.problems(httpMap, "HTTP_CALL step '" + id + "'", true));
                if (httpMap != null && io.mateu.workflow.analysis.HttpCallRules.isUnexpandedOperation(httpMap)) {
                    var reference = io.mateu.workflow.analysis.ConnectorRules.reference(String.valueOf(httpMap.get("operation")));
                    if (reference != null) {
                        violations.addAll(io.mateu.workflow.analysis.ConnectorRules.useProblems(httpMap, connector(reference),
                                "HTTP_CALL step '" + id + "'"));
                    }
                }
                if (httpMap != null) {
                    JsonNode input = http.get("input");
                    if (input != null && input.isObject()) {
                        input.properties().forEach(entry -> checkTemplate(entry.getValue(),
                                "step '" + id + "' http.input." + entry.getKey(), violations));
                    }
                    checkResponseRules(http, "step '" + id + "' http", violations);
                    for (var field : List.of("url", "path", "query", "headers", "body", "bodyTemplate")) {
                        var value = http.get(field);
                        if (value != null && !value.toString().contains("${secret:")) {
                            checkTemplate(value, "step '" + id + "' http." + field, violations);
                        }
                    }
                    JsonNode output = http.get("output");
                    if (output != null && output.isObject()) {
                        output.properties().forEach(entry -> checkJexl(entry.getValue().asText(),
                                "step '" + id + "' http.output." + entry.getKey(), violations));
                    }
                }
            }
            if ("LLM_CALL".equals(type)) {
                JsonNode llm = step.get("llm");
                @SuppressWarnings("unchecked")
                var llmMap = llm == null || !llm.isObject() ? null
                        : (java.util.Map<String, Object>) TEMPLATE_READER.convertValue(llm, java.util.Map.class);
                violations.addAll(io.mateu.workflow.analysis.LlmCallRules.problems(llmMap, "LLM_CALL step '" + id + "'"));
                if (llmMap != null) {
                    for (var field : List.of("system", "prompt")) {
                        var value = llm.get(field);
                        if (value != null && !value.toString().contains("${secret:")) {
                            checkTemplate(value, "step '" + id + "' llm." + field, violations);
                        }
                    }
                    JsonNode output = llm.get("output");
                    if (output != null && output.isObject()) {
                        output.properties().forEach(entry -> checkJexl(entry.getValue().asText(),
                                "step '" + id + "' llm.output." + entry.getKey(), violations));
                    }
                }
            }
            checkMoment(step.get("until"), "TIMER step '" + id + "' until", true, violations);
            checkMoment(step.get("deadline"), "Step '" + id + "' deadline", false, violations);
            JsonNode onEvent = step.get("onEvent");
            if (onEvent != null && onEvent.isObject()) {
                String where = "Step '" + id + "' onEvent";
                violations.addAll(io.mateu.workflow.analysis.EventTriggerRules.onEventPlacementViolations(id, type, true));
                violations.addAll(io.mateu.workflow.analysis.EventTriggerRules.sourceViolations(
                        text(onEvent, "destination"), text(onEvent, "type"), where));
                checkEventReading(onEvent, "correlationKey", where, violations);
            }
            String buffer = text(step, "buffer");
            if (isSet(buffer)) {
                if (!"WAIT_FOR_MESSAGE".equals(type)) {
                    violations.add("Step '" + id + "' declares a buffer, which only a WAIT_FOR_MESSAGE has.");
                } else {
                    try {
                        var ttl = java.time.Duration.parse(buffer.trim());
                        if (ttl.isNegative() || ttl.isZero()) {
                            violations.add("Step '" + id + "' buffer '" + buffer + "' must be a positive duration.");
                        }
                    } catch (java.time.format.DateTimeParseException e) {
                        violations.add("Step '" + id + "' buffer '" + buffer
                                + "' is not an ISO-8601 duration (PT24H, P2D).");
                    }
                }
            }
            retryPolicyViolations(step.get("retryPolicy"), "Step '" + id + "'", violations);
            // awaitReply: the engine's own rules (definition-analysis), then its expression and templates.
            JsonNode awaitReply = step.get("awaitReply");
            boolean hasAwaitReply = awaitReply != null && awaitReply.isObject();
            JsonNode replyEvent = hasAwaitReply ? awaitReply.get("onEvent") : null;
            boolean hasReplyEvent = replyEvent != null && replyEvent.isObject();
            violations.addAll(io.mateu.workflow.analysis.AwaitReplyRules.violations(id, type, hasAwaitReply,
                    hasAwaitReply ? text(awaitReply, "messageName") : null,
                    hasAwaitReply ? text(awaitReply, "correlationExpression") : null,
                    hasReplyEvent,
                    hasReplyEvent ? text(replyEvent, "destination") : null,
                    hasReplyEvent ? text(replyEvent, "type") : null));
            if (hasAwaitReply) {
                String replyCorrelation = text(awaitReply, "correlationExpression");
                if (isSet(replyCorrelation)) {
                    checkJexl(replyCorrelation, "step '" + id + "' awaitReply.correlationExpression", violations);
                }
                if (hasReplyEvent) {
                    checkEventReading(replyEvent, "correlationKey", "Step '" + id + "' awaitReply.onEvent", violations);
                }
            }
            // forEach / repeat / loopBack: their shape is LoopRules' (below); their expressions here.
            JsonNode forEach = step.get("forEach");
            if (forEach != null && forEach.isObject()) {
                checkJexl(text(forEach, "items"), "step '" + id + "' forEach.items", violations);
                checkJexl(text(forEach, "outputElement"), "step '" + id + "' forEach.outputElement", violations);
                checkJexl(text(forEach, "label"), "step '" + id + "' forEach.label", violations);
                checkJexl(text(forEach, "itemKey"), "step '" + id + "' forEach.itemKey", violations);
                String completion = text(forEach, "completion");
                if (isSet(completion) && !"all".equalsIgnoreCase(completion.trim()) && !"any".equalsIgnoreCase(completion.trim())) {
                    checkJexl(completion, "step '" + id + "' forEach.completion", violations);
                }
            }
            JsonNode repeat = step.get("repeat");
            if (repeat != null && repeat.isObject()) {
                checkJexl(text(repeat, "until"), "step '" + id + "' repeat.until", violations);
            }
            JsonNode loopBack = step.get("loopBack");
            if (loopBack != null && loopBack.isObject() && isSet(text(loopBack, "while"))) {
                checkJexl(text(loopBack, "while"), "step '" + id + "' loopBack.while", violations);
            }
            // USER_TASK assignment and escalation: the engine's own UserTaskRules, then their templates.
            checkUserTask(step, id, type, ids, violations);
            JsonNode event = step.get("event");
            if (event != null && event.isObject()) {
                checkTemplate(event.get("payload"), "step '" + id + "' event.payload", violations);
                checkTemplate(event.get("payloadTemplate"), "step '" + id + "' event.payloadTemplate", violations);
                checkTemplate(event.get("key"), "step '" + id + "' event.key", violations);
            }
        }
        // Cycle detection: DFS (white/grey/black) over the multi-edge precondition graph —
        // revisiting a grey node means a cycle, and none of those steps could ever run.
        java.util.Map<String, List<String>> preconditionGraph = new java.util.HashMap<>();
        for (JsonNode step : steps) {
            String id = text(step, "id");
            if (id != null) {
                preconditionGraph.put(id, preconditions(step));
            }
        }
        Set<String> acyclic = new HashSet<>();
        int violationsBeforeCycles = violations.size();
        for (String start : preconditionGraph.keySet()) {
            findPreconditionCycle(start, preconditionGraph, new java.util.LinkedHashSet<>(), acyclic, violations);
        }
        // The REPLY rules run the engine's own analysis (definition-analysis), which assumes an
        // acyclic graph — so only once the cycle check found nothing.
        if (violations.size() == violationsBeforeCycles) {
            violations.addAll(loopAnalysis(wf).errors());
            violations.addAll(groupProblems(wf));
            violations.addAll(routeProblems(wf));
            violations.addAll(replyAnalysis(wf).errors());
        }
    }

    /** The shared on-timeout branch and compensation target rules (definition-analysis {@code RouteRules}). */
    private static List<String> routeProblems(JsonNode wf) {
        JsonNode steps = wf.get("steps");
        List<io.mateu.workflow.analysis.RouteRules.Node> nodes = new ArrayList<>();
        if (steps != null && steps.isArray()) {
            for (JsonNode step : steps) {
                String id = text(step, "id");
                if (id == null) continue;
                List<String> escalateTos = new ArrayList<>();
                JsonNode escalation = step.get("escalation");
                if (escalation != null && escalation.isArray()) {
                    for (JsonNode entry : escalation) {
                        String escalateTo = entry.isObject() ? text(entry, "escalateTo") : null;
                        if (isSet(escalateTo)) escalateTos.add(escalateTo);
                    }
                }
                nodes.add(new io.mateu.workflow.analysis.RouteRules.Node(id, text(step, "type"), preconditions(step),
                        text(step, "onTimeoutStepId"), escalateTos, text(step, "compensationStepId")));
            }
        }
        return io.mateu.workflow.analysis.RouteRules.check(nodes);
    }

    /**
     * A PROCESS step's inline body is a workflow of its own (the engine runs it as
     * {@code <workflow>.<step>}), held to every rule a definition is; each of its problems is reported
     * with where it is, {@code <workflow>.<step>: …}, nested bodies compounding.
     */
    private void addInlineBodySemantics(String workflowId, String stepId, JsonNode body, List<String> violations) {
        String bodyId = workflowId + "." + stepId;
        var child = TEMPLATE_READER.createObjectNode();
        child.put("id", bodyId);
        child.set("steps", body);
        var inner = new ArrayList<String>();
        addWorkflowSemantics(child, inner);
        for (String problem : inner) {
            violations.add(problem.startsWith(bodyId + ".") || problem.startsWith(bodyId + ":")
                    ? problem : bodyId + ": " + problem);
        }
    }

    /**
     * A payload template: its {@code ${…}} must be well formed and every expression must parse — the
     * same syntax (definition-analysis) the engine renders with.
     */
    /** A moment ({@code until} / {@code deadline}): its rules, then the templates in its date and zone. */
    private void checkMoment(JsonNode moment, String where, boolean allowIfPast, List<String> violations) {
        if (moment == null || moment.isNull()) {
            return;
        }
        Object generic = TEMPLATE_READER.convertValue(moment, Object.class);
        var problems = io.mateu.workflow.analysis.MomentRules.problems(generic, where, allowIfPast);
        violations.addAll(problems);
        if (problems.isEmpty()) {
            checkTemplate(moment.isTextual() ? moment : moment.get("date"), where + " date", violations);
            checkTemplate(moment.get("zone"), where + " zone", violations);
        }
    }

    /** A trigger's or an onEvent's filter (JEXL) and its text template and variable templates. */
    private void checkEventReading(JsonNode source, String textTemplateField, String where, List<String> violations) {
        String filter = text(source, "filter");
        if (isSet(filter)) {
            checkJexl(filter, where + " filter", violations);
        }
        checkTemplate(source.get(textTemplateField), where + " " + textTemplateField, violations);
        checkTemplate(source.get("variables"), where + " variables", violations);
    }

    /** A USER_TASK's assignment and escalation (definition-analysis {@code UserTaskRules}), then every template in them. */
    @SuppressWarnings("unchecked")
    private void checkUserTask(JsonNode step, String id, String type, Set<String> ids, List<String> violations) {
        JsonNode assignment = step.get("assignment");
        JsonNode escalation = step.get("escalation");
        boolean hasAssignment = assignment != null && assignment.isObject();
        boolean hasEscalation = escalation != null && escalation.isArray() && !escalation.isEmpty();
        if (!hasAssignment && !hasEscalation) {
            return;
        }
        Map<String, Object> assignmentMap = hasAssignment ? TEMPLATE_READER.convertValue(assignment, Map.class) : null;
        List<Map<String, Object>> entries = new ArrayList<>();
        if (hasEscalation) {
            escalation.forEach(entry -> entries.add(entry.isObject() ? TEMPLATE_READER.convertValue(entry, Map.class) : null));
        }
        JsonNode forEach = step.get("forEach");
        JsonNode deadline = step.get("deadline");
        var problems = io.mateu.workflow.analysis.UserTaskRules.violations(id, type, assignmentMap,
                hasEscalation ? entries : null, forEach != null && forEach.isObject(),
                deadline != null && !deadline.isNull(), ids);
        violations.addAll(problems);
        if (!problems.isEmpty()) {
            return;
        }
        if (hasAssignment) {
            checkTemplate(assignment, "USER_TASK step '" + id + "' assignment", violations);
        }
        for (int i = 0; hasEscalation && i < escalation.size(); i++) {
            JsonNode entry = escalation.get(i);
            String where = "USER_TASK step '" + id + "' escalation[" + i + "]";
            checkTemplate(entry.get("to"), where + ".to", violations);
            JsonNode publishEvent = entry.get("publishEvent");
            if (publishEvent != null && publishEvent.isObject()) {
                checkTemplate(publishEvent.get("payload"), where + ".publishEvent.payload", violations);
                checkTemplate(publishEvent.get("payloadTemplate"), where + ".publishEvent.payloadTemplate", violations);
                checkTemplate(publishEvent.get("key"), where + ".publishEvent.key", violations);
            }
        }
    }

    /** {@code errorWhen} and named {@code errors}: expressions over the response, on a step or a connector operation. */
    private void checkResponseRules(JsonNode block, String where, List<String> violations) {
        JsonNode errorWhen = block.get("errorWhen");
        if (errorWhen != null && errorWhen.isTextual()) {
            checkJexl(errorWhen.asText(), where + ".errorWhen", violations);
        }
        JsonNode errors = block.get("errors");
        if (errors != null && errors.isObject()) {
            errors.properties().forEach(entry -> {
                JsonNode when = entry.getValue().get("when");
                if (when != null && when.isTextual()) {
                    checkJexl(when.asText(), where + ".errors." + entry.getKey() + ".when", violations);
                }
            });
        }
    }

    /** A connector: the shared rules (definition-analysis {@code ConnectorRules}), then its templates and expressions. */
    private void addConnectorSemantics(JsonNode connector, List<String> violations) {
        Map<?, ?> document = TEMPLATE_READER.convertValue(connector, Map.class);
        violations.addAll(io.mateu.workflow.analysis.ConnectorRules.documentProblems(document, "connector"));
        JsonNode operations = connector.get("operations");
        if (operations == null || !operations.isObject()) {
            return;
        }
        operations.properties().forEach(entry -> {
            var where = "connector operation '" + entry.getKey() + "'";
            JsonNode operation = entry.getValue();
            for (var field : List.of("path", "query", "headers", "body", "bodyTemplate")) {
                checkTemplate(operation.get(field), where + " " + field, violations);
            }
            JsonNode output = operation.get("output");
            if (output != null && output.isObject()) {
                output.properties().forEach(out -> {
                    JsonNode from = out.getValue().get("from");
                    if (from != null && from.isTextual()) {
                        checkJexl(from.asText(), where + " output '" + out.getKey() + "'", violations);
                    }
                });
            }
            checkResponseRules(operation, where, violations);
        });
    }

    /** A polling trigger's templates and expressions: the request's, items, itemId and cursor. */
    private void checkPoll(JsonNode poll, String where, List<String> violations) {
        if (!poll.isObject()) {
            return;
        }
        JsonNode http = poll.get("http");
        if (http != null && http.isObject()) {
            for (String field : List.of("url", "path", "query", "headers", "body", "bodyTemplate", "input")) {
                JsonNode value = http.get(field);
                if (value != null && !value.toString().contains("${secret:")) {
                    checkTemplate(value, where + " poll.http." + field, violations);
                }
            }
            checkResponseRules(http, where + " poll.http", violations);
        }
        String items = text(poll, "items");
        if (isSet(items)) {
            checkJexl(items, where + " poll.items", violations);
        }
        checkTemplate(poll.get("itemId"), where + " poll.itemId", violations);
        checkTemplate(poll.get("cursor"), where + " poll.cursor", violations);
    }

    private void checkTemplate(JsonNode template, String where, List<String> violations) {
        if (template == null || template.isNull()) {
            return;
        }
        List<java.util.Map.Entry<String, String>> expressions;
        try {
            expressions = io.mateu.workflow.analysis.TemplateSyntax.expressions(
                    TEMPLATE_READER.convertValue(template, Object.class), where);
        } catch (io.mateu.workflow.analysis.TemplateSyntax.TemplateSyntaxException e) {
            violations.add(where + ": " + e.getMessage());
            return;
        }
        for (var expression : expressions) {
            checkJexl(expression.getValue(), expression.getKey(), violations);
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper TEMPLATE_READER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** The shared loop and multi-instance rules (definition-analysis {@code LoopRules}) over this document's steps. */
    private static io.mateu.workflow.analysis.LoopRules.Report loopAnalysis(JsonNode wf) {
        JsonNode steps = wf.get("steps");
        List<io.mateu.workflow.analysis.LoopRules.Node> nodes = new ArrayList<>();
        if (steps != null && steps.isArray()) {
            for (JsonNode step : steps) {
                String id = text(step, "id");
                if (id == null) continue;
                nodes.add(new io.mateu.workflow.analysis.LoopRules.Node(id, text(step, "type"), preconditions(step),
                        text(step, "compensationStepId"), block(step, "forEach"), block(step, "repeat"),
                        block(step, "loopBack"),
                        block(step, "awaitReply") != null
                                && ("HTTP_CALL".equals(text(step, "type")) || "PUBLISH_EVENT".equals(text(step, "type")))));
            }
        }
        return io.mateu.workflow.analysis.LoopRules.analyze(nodes);
    }

    /** The shared step-group and compensation-fallback rules (definition-analysis {@code GroupRules}). */
    private static List<String> groupProblems(JsonNode wf) {
        JsonNode steps = wf.get("steps");
        List<io.mateu.workflow.analysis.GroupRules.Node> nodes = new ArrayList<>();
        if (steps != null && steps.isArray()) {
            for (JsonNode step : steps) {
                String id = text(step, "id");
                if (id == null) continue;
                var loopBack = block(step, "loopBack");
                nodes.add(new io.mateu.workflow.analysis.GroupRules.Node(id, text(step, "type"), text(step, "group"),
                        preconditions(step), text(step, "compensationStepId"), text(step, "onErrorStepId"),
                        loopBack == null || loopBack.get("to") == null ? null : String.valueOf(loopBack.get("to"))));
            }
        }
        List<io.mateu.workflow.analysis.GroupRules.Group> groups = new ArrayList<>();
        JsonNode declared = wf.get("groups");
        if (declared != null && declared.isArray()) {
            for (JsonNode group : declared) {
                groups.add(new io.mateu.workflow.analysis.GroupRules.Group(text(group, "id"), text(group, "onError"),
                        text(group, "onTimeout")));
            }
        }
        return io.mateu.workflow.analysis.GroupRules.check(groups, nodes);
    }

    /** The engine's RetryPolicy rules: durations that parse and are positive, a max no shorter than the backoff. */
    private static void retryPolicyViolations(JsonNode policy, String where, List<String> violations) {
        if (policy == null || !policy.isObject()) {
            return;
        }
        java.time.Duration backoff = positiveDuration(text(policy, "backoff"), where + ": retryPolicy.backoff", violations);
        java.time.Duration max = positiveDuration(text(policy, "max"), where + ": retryPolicy.max", violations);
        if (backoff != null && max != null && max.compareTo(backoff) < 0) {
            violations.add(where + ": retryPolicy.max is shorter than its backoff");
        }
    }

    private static java.time.Duration positiveDuration(String text, String where, List<String> violations) {
        if (!isSet(text)) {
            return null;
        }
        try {
            var duration = java.time.Duration.parse(text.trim());
            if (!duration.isNegative() && !duration.isZero()) {
                return duration;
            }
        } catch (java.time.format.DateTimeParseException e) {
            // reported below
        }
        violations.add(where + " '" + text + "' is not a positive ISO-8601 duration");
        return null;
    }

        private static java.util.Map<?, ?> block(JsonNode step, String field) {
        JsonNode value = step.get(field);
        return value == null || !value.isObject() ? null : TEMPLATE_READER.convertValue(value, java.util.Map.class);
    }

    /** The shared REPLY path analysis over this document's steps. */
    private static io.mateu.workflow.analysis.ReplyPathAnalyzer.Report replyAnalysis(JsonNode wf) {
        JsonNode steps = wf.get("steps");
        List<io.mateu.workflow.analysis.ReplyPathAnalyzer.Node> nodes = new ArrayList<>();
        if (steps != null && steps.isArray()) {
            for (JsonNode step : steps) {
                String id = text(step, "id");
                if (id == null) continue;
                nodes.add(new io.mateu.workflow.analysis.ReplyPathAnalyzer.Node(id, text(step, "type"),
                        preconditions(step), text(step, "onTimeoutStepId"), text(step, "compensationStepId")));
            }
        }
        JsonNode sync = wf.get("syncInvocation");
        boolean syncEnabled = sync != null && sync.path("enabled").asBoolean(false);
        return io.mateu.workflow.analysis.ReplyPathAnalyzer.analyze(nodes, syncEnabled);
    }

    /**
     * The effective precondition ids of a step: the plural {@code preconditionStepIds} when
     * non-empty, else the singular {@code preconditionStepId}, else none — mirroring
     * {@code Step.preconditionIds()} in the engine.
     */
    /**
     * The steps this one waits for, whichever of the three spellings the definition uses — the
     * same precedence the engine applies in {@code Step.resolvedPreconditions()}: the {@code
     * preconditions} links first, then the plural ids, then the singular. Reading only the older
     * two would make every link-declared step look like it waits for nothing, which the roots rule
     * reports as a step nothing would ever start.
     */
    private static List<String> preconditions(JsonNode step) {
        JsonNode links = step.get("preconditions");
        if (links != null && links.isArray() && !links.isEmpty()) {
            List<String> result = new ArrayList<>();
            for (JsonNode link : links) {
                String stepId = text(link, "stepId");
                if (isSet(stepId)) {
                    result.add(stepId);
                }
            }
            return result;
        }
        JsonNode plural = step.get("preconditionStepIds");
        if (plural != null && plural.isArray() && !plural.isEmpty()) {
            List<String> result = new ArrayList<>();
            for (JsonNode id : plural) {
                if (id.isTextual()) {
                    result.add(id.asText());
                }
            }
            return result;
        }
        String singular = text(step, "preconditionStepId");
        return isSet(singular) ? List.of(singular) : List.of();
    }

    /** DFS step for cycle detection: {@code path} is the grey set (current walk), {@code acyclic} the black set. */
    private static void findPreconditionCycle(String stepId, java.util.Map<String, List<String>> preconditions,
                                              java.util.LinkedHashSet<String> path, Set<String> acyclic,
                                              List<String> violations) {
        if (acyclic.contains(stepId)) return;
        if (!path.add(stepId)) {
            violations.add("Steps form a precondition cycle (" + String.join(" → ", path)
                    + " → " + stepId + "), so none of them could ever run.");
            return;
        }
        for (String preconditionStepId : preconditions.getOrDefault(stepId, List.of())) {
            findPreconditionCycle(preconditionStepId, preconditions, path, acyclic, violations);
        }
        path.remove(stepId);
        acyclic.add(stepId);
    }

    // --- Rule semantics: mirror RuleValidator (row arity + JEXL parseability). ---

    private void addRuleSemantics(JsonNode rule, List<String> violations) {
        // Rule type is serialized lowercase-hyphenated in the DSL (RuleType @JsonValue).
        String type = text(rule, "type");
        if ("expression".equals(type)) {
            String when = text(rule, "when");
            if (isSet(when)) {
                checkJexl(when, "when", violations);
            }
            JsonNode then = rule.get("then");
            if (then != null && then.isArray()) {
                for (JsonNode assignment : then) {
                    String name = text(assignment, "name");
                    checkJexl(text(assignment, "expression"), "then." + name, violations);
                }
            }
        } else if ("decision-table".equals(type)) {
            int inputs = size(rule.get("inputs"));
            int outputs = size(rule.get("outputs"));
            JsonNode rows = rule.get("rows");
            if (rows != null && rows.isArray()) {
                for (int i = 0; i < rows.size(); i++) {
                    JsonNode row = rows.get(i);
                    JsonNode when = row.get("when");
                    JsonNode then = row.get("then");
                    if (size(when) != inputs) {
                        violations.add("row " + i + ": 'when' must have " + inputs + " cells (one per input)");
                    }
                    if (size(then) != outputs) {
                        violations.add("row " + i + ": 'then' must have " + outputs + " cells (one per output)");
                    } else {
                        for (int c = 0; c < then.size(); c++) {
                            if (then.get(c).isTextual()) {
                                checkJexl(then.get(c).asText(), "row " + i + " then[" + c + "]", violations);
                            }
                        }
                    }
                }
            }
        }
    }

    private void checkJexl(String expression, String where, List<String> violations) {
        if (expression == null) return;
        try {
            jexl.createExpression(expression);
            // The engine's sandbox allows a lambda only as an argument of the function library.
            io.mateu.workflow.analysis.LambdaGuard.check(expression, where);
        } catch (Exception e) {
            violations.add(where + ": invalid JEXL expression '" + expression + "' (" + e.getMessage() + ")");
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null) return null;
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    private static boolean has(JsonNode node, String field) {
        var value = node.get(field);
        return value != null && !value.isNull();
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    private static int size(JsonNode arrayNode) {
        return arrayNode != null && arrayNode.isArray() ? arrayNode.size() : 0;
    }
}
