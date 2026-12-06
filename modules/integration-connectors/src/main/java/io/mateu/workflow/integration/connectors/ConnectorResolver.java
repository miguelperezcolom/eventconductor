package io.mateu.workflow.integration.connectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.analysis.ConnectorRules;
import io.mateu.workflow.analysis.HttpCallRules;
import io.mateu.workflow.application.out.WorkflowDefinitionExpander;
import io.mateu.workflow.domain.aggregates.EventTrigger;
import io.mateu.workflow.domain.aggregates.HttpCall;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Expands every HTTP_CALL step that names a connector operation into the plain request it stands for, when the
 * definition is imported — so what is stored and run is an ordinary HTTP_CALL (its runtime, retries, SSRF guard,
 * metrics and logs), and nothing at run time needs the connector.
 *
 * <p>For {@code http: { operation: slack/chat.postMessage, auth: { credential: slack-acme }, input: {...} }}:
 * <ul>
 *   <li>the reference is pinned: {@code slack@<latest>/chat.postMessage} (a pinned one is kept as written);</li>
 *   <li>the request is the operation's — method, {@code url} = the connector's {@code baseUrl} + path (or, when
 *       the step names a {@code connection}, that connection with the path), query, headers, body — templates
 *       over the operation's inputs, which the step's {@code input} gives (templates over the process);</li>
 *   <li>{@code output}: the operation's outputs under their own names, or the step's mapping, where a value that
 *       is an output's name stands for that output's expression;</li>
 *   <li>{@code successStatus}, {@code retryOn} and {@code errorWhen}: the step's, else the operation's; named
 *       {@code errors}: the step's first, then the operation's it does not redefine;</li>
 *   <li>{@code auth: { credential }} gains {@code accepts}, the credential types the connector takes, checked
 *       when the credential is opened (the store is not known here).</li>
 * </ul>
 * The step keeps {@code operation} and gains {@code operationTitle}, which the graph shows. A step already
 * expanded (it has a {@code url} or {@code path}) is left as it is.
 *
 * <p>A polling trigger's {@code poll.http} may name an operation too (a list endpoint polled for new items):
 * it is expanded the same way, except that a poll takes no {@code output} or {@code retryOn} — its response
 * is read by {@code items} / {@code itemId} / {@code cursor}, and a failed poll is tried again with back-off.
 */
public class ConnectorResolver implements WorkflowDefinitionExpander {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ConnectorRegistry registry;

    public ConnectorResolver(ConnectorRegistry registry) {
        this.registry = registry;
    }

    @Override
    public WorkflowDefinition expand(WorkflowDefinition definition) {
        if (definition == null) {
            return null;
        }
        var result = definition;
        if (definition.steps() != null && anyOperation(definition.steps())) {
            result = result.withSteps(definition.steps().stream().map(step -> expandStep(definition, step)).toList());
        }
        if (definition.triggers() != null && definition.triggers().stream().anyMatch(ConnectorResolver::pollsOperation)) {
            result = result.withTriggers(definition.triggers().stream()
                    .map(trigger -> pollsOperation(trigger) ? expandPoll(definition, trigger) : trigger).toList());
        }
        return result;
    }

    private static boolean pollsOperation(EventTrigger trigger) {
        return trigger != null && trigger.poll() != null && trigger.poll().http() != null
                && trigger.poll().http().operation() != null;
    }

    private EventTrigger expandPoll(WorkflowDefinition definition, EventTrigger trigger) {
        var http = trigger.poll().http();
        var expanded = expandHttp(http, "Polling trigger '" + trigger.id() + "' in workflow '" + definition.id() + "'", true);
        return expanded == http ? trigger : trigger.withPoll(trigger.poll().withHttp(expanded));
    }

    private static boolean anyOperation(List<Step> steps) {
        return steps != null && steps.stream().anyMatch(step -> step != null
                && (step.http() != null && step.http().operation() != null || anyOperation(step.steps())));
    }

    private Step expandStep(WorkflowDefinition definition, Step original) {
        // An inline PROCESS body's steps are expanded as the definition's own are.
        final Step step = original.steps() == null || original.steps().isEmpty() ? original
                : original.withSteps(original.steps().stream().map(inner -> expandStep(definition, inner)).toList());
        if (!StepType.HTTP_CALL.equals(step.type()) || step.http() == null || step.http().operation() == null) {
            return step;
        }
        var http = step.http();
        var expanded = expandHttp(http, "Step '" + step.id() + "' in workflow '" + definition.id() + "'", false);
        return expanded == http ? step : step.withHttp(expanded);
    }

    /** An http block that names an operation, expanded; {@code http} itself when it is expanded already. */
    private HttpCall expandHttp(HttpCall http, String where, boolean poll) {
        @SuppressWarnings("unchecked")
        Map<String, Object> asMap = JSON.convertValue(http, Map.class);
        if (!HttpCallRules.isUnexpandedOperation(asMap)) {
            return http;
        }
        var problems = new ArrayList<>(HttpCallRules.problems(asMap, where, true));
        var reference = ConnectorRules.reference(http.operation());
        if (reference == null || !problems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", problems));
        }
        var connector = (reference.version() == null ? registry.findLatest(reference.connector())
                : registry.find(reference.connector(), reference.version())).orElse(null);
        @SuppressWarnings("unchecked")
        Map<String, Object> connectorMap = connector == null ? null : JSON.convertValue(connector, Map.class);
        problems.addAll(ConnectorRules.useProblems(asMap, connectorMap, where));
        if (connector == null) {
            problems.add(loadFailuresHint());
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", problems).trim());
        }
        var operation = connector.operations().get(reference.operation());
        return expanded(http, connector, reference, operation, poll);
    }

    static HttpCall expanded(HttpCall http, Connector connector, ConnectorRules.Reference reference,
                             Connector.Operation operation) {
        return expanded(http, connector, reference, operation, false);
    }

    static HttpCall expanded(HttpCall http, Connector connector, ConnectorRules.Reference reference,
                             Connector.Operation operation, boolean poll) {
        var viaConnection = http.connection() != null && !http.connection().isBlank();
        var path = operation.path() == null ? "" : operation.path();
        String url = null;
        String connectionPath = null;
        if (viaConnection) {
            connectionPath = path.isEmpty() ? "/" : path;
        } else {
            var base = connector.baseUrl();
            url = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + path;
        }
        return new HttpCall(
                viaConnection ? http.connection() : null,
                operation.method() == null ? "GET" : operation.method().toUpperCase(),
                url,
                connectionPath,
                operation.query(),
                operation.headers(),
                operation.body(),
                operation.bodyTemplate(),
                http.successStatus() != null ? http.successStatus() : operation.successStatus(),
                poll ? null : outputs(http.output(), operation),
                auth(http.auth(), connector),
                poll ? null : http.retryOn() != null ? http.retryOn() : operation.retryOn(),
                http.errorWhen() != null ? http.errorWhen() : operation.errorWhen(),
                errors(http.errors(), operation.errors()),
                reference.pinned(connector.version()),
                connector.displayTitle() + " · " + operation.displayTitle(reference.operation()),
                inputs(http.input(), operation));
    }

    /** The step's inputs, with each declared default for an input it does not give. Never null: input mode. */
    private static Map<String, Object> inputs(Map<String, Object> given, Connector.Operation operation) {
        var inputs = new LinkedHashMap<String, Object>();
        if (operation.input() != null) {
            operation.input().forEach((name, spec) -> {
                if ((given == null || !given.containsKey(name)) && spec != null && spec.defaultValue() != null) {
                    inputs.put(name, spec.defaultValue());
                }
            });
        }
        if (given != null) {
            inputs.putAll(given);
        }
        return inputs;
    }

    private static Map<String, String> outputs(Map<String, String> stepOutput, Connector.Operation operation) {
        var declared = operation.output() == null ? Map.<String, Connector.Output>of() : operation.output();
        var outputs = new LinkedHashMap<String, String>();
        if (stepOutput == null) {
            declared.forEach((name, output) -> outputs.put(name, output.from()));
        } else {
            stepOutput.forEach((variable, value) -> {
                var named = value == null ? null : declared.get(value.trim());
                outputs.put(variable, named != null ? named.from() : value);
            });
        }
        return outputs.isEmpty() ? null : outputs;
    }

    private static Map<String, HttpCall.NamedError> errors(Map<String, HttpCall.NamedError> step,
                                                           Map<String, HttpCall.NamedError> operation) {
        var errors = new LinkedHashMap<String, HttpCall.NamedError>();
        if (step != null) {
            errors.putAll(step);
        }
        if (operation != null) {
            operation.forEach(errors::putIfAbsent);
        }
        return errors.isEmpty() ? null : errors;
    }

    /** {@code { credential }} gains the material types the connector takes, unless the step said otherwise. */
    private static Object auth(Object auth, Connector connector) {
        if (!(auth instanceof Map<?, ?> named) || !named.containsKey("credential") || named.containsKey("accepts")
                || connector.auth() == null || connector.auth().types() == null || connector.auth().types().isEmpty()) {
            return auth;
        }
        var accepts = connector.auth().types().stream().map(ConnectorResolver::material).distinct().toList();
        var withAccepts = new LinkedHashMap<String, Object>();
        named.forEach((key, value) -> withAccepts.put(String.valueOf(key), value));
        withAccepts.put("accepts", accepts);
        return withAccepts;
    }

    /** What a credential of {@code type} reaches a request as: an OAuth2 credential is a bearer token. */
    static String material(String type) {
        return type != null && type.startsWith("oauth2-") ? "bearer" : type;
    }

    private String loadFailuresHint() {
        var failures = registry.failures();
        if (failures.isEmpty()) {
            return "Connectors are loaded from connectors/**/*.ecconnector on the classpath and from"
                    + " workflow.connectors.directories.";
        }
        return "Connector files that failed to load: " + failures.stream()
                .map(failure -> failure.location() + " (" + String.join(" ", failure.problems()) + ")").toList() + ".";
    }
}
