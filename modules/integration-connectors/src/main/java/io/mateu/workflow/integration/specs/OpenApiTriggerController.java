package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.sync.SyncInvocationRejectedException;
import io.mateu.workflow.application.sync.SyncInvocationService;
import io.mateu.workflow.domain.aggregates.EventTrigger;
import io.mateu.workflow.domain.aggregates.ProcessReply;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.InboundEvents;
import io.mateu.workflow.template.Templates;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.security.FlowAuthorizationService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The HTTP endpoints of the definitions' OpenAPI triggers: {@code <method> /workflow/api/openapi/<workflow><path>},
 * the method and path of the trigger's operation. A request is authorized by the operation's security, validated
 * against its parameters and body, mapped to the process's business key and variables by the trigger's templates
 * (over {@code path}, {@code query}, {@code headers}, {@code body}/{@code data} and {@code idempotencyKey}), and
 * starts a process:
 * <ul>
 *   <li>a definition with {@code syncInvocation.enabled} is invoked synchronously: its {@code REPLY} is the
 *       response, with the operation's success status, checked against the operation's response schema; past the
 *       deadline, 202 and the process carries on;</li>
 *   <li>any other: 202 with the process id.</li>
 * </ul>
 * The {@code Idempotency-Key} header (or the trigger's {@code businessKey}) makes a retry find the process it
 * started. Registered only when {@code workflow.openapi-triggers.enabled}.
 */
@Slf4j
@RestController
public class OpenApiTriggerController {

    static final String PREFIX = "/workflow/api/openapi/";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SHA256_PREFIX = "{sha256}";
    private static final Pattern PATH_PARAM = Pattern.compile("\\{([^}/]+)}");

    private final WorkflowDefinitionRepository definitions;
    private final ProcessOperationsService processes;
    private final ObjectProvider<SyncInvocationService> sync;
    private final ObjectProvider<CallerResolver> callers;
    private final OpenApiTriggerProperties properties;

    public OpenApiTriggerController(WorkflowDefinitionRepository definitions, ProcessOperationsService processes,
                                    ObjectProvider<SyncInvocationService> sync, ObjectProvider<CallerResolver> callers,
                                    OpenApiTriggerProperties properties) {
        this.definitions = definitions;
        this.processes = processes;
        this.sync = sync;
        this.callers = callers;
        this.properties = properties;
    }

    /** A request refused before any process: status and the problems to tell the caller. */
    static final class Refused extends RuntimeException {
        final HttpStatus status;
        final List<String> problems;

        Refused(HttpStatus status, String message, List<String> problems) {
            super(message);
            this.status = status;
            this.problems = problems;
        }

        Refused(HttpStatus status, String message) {
            this(status, message, List.of());
        }
    }

    @RequestMapping(PREFIX + "**")
    public ResponseEntity<?> serve(HttpServletRequest request) {
        try {
            return handle(request);
        } catch (Refused e) {
            var problem = ProblemDetail.forStatusAndDetail(e.status, e.getMessage());
            if (!e.problems.isEmpty()) problem.setProperty("errors", e.problems);
            var response = ResponseEntity.status(e.status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
            if (e.status == HttpStatus.UNAUTHORIZED) response.header("WWW-Authenticate", "Basic realm=\"eventconductor\", Bearer");
            return response.body(problem);
        }
    }

    private ResponseEntity<?> handle(HttpServletRequest request) {
        var rest = request.getRequestURI().substring(request.getContextPath().length());
        if (!rest.startsWith(PREFIX)) throw new Refused(HttpStatus.NOT_FOUND, "Not an OpenAPI trigger endpoint.");
        rest = rest.substring(PREFIX.length());
        int slash = rest.indexOf('/');
        var workflowId = URLDecoder.decode(slash < 0 ? rest : rest.substring(0, slash), StandardCharsets.UTF_8);
        var path = slash < 0 ? "/" : rest.substring(slash);
        var definition = definitions.findById(workflowId).orElse(null);
        if (definition == null || definition.triggers() == null) {
            throw new Refused(HttpStatus.NOT_FOUND, "No OpenAPI trigger of workflow '" + workflowId + "' serves " + path + ".");
        }
        Match match = null;
        boolean pathKnown = false;
        for (var trigger : definition.identifiedTriggers()) {
            if (!trigger.servesOpenApi() || trigger.api() == null) continue;
            var params = matchPath(String.valueOf(trigger.api().get("path")), path);
            if (params == null) continue;
            pathKnown = true;
            if (request.getMethod().equalsIgnoreCase(String.valueOf(trigger.api().get("method")))) {
                match = new Match(trigger, params);
                break;
            }
        }
        if (match == null) {
            throw pathKnown ? new Refused(HttpStatus.METHOD_NOT_ALLOWED, request.getMethod() + " is not an operation of " + path + ".")
                    : new Refused(HttpStatus.NOT_FOUND, "No OpenAPI trigger of workflow '" + workflowId + "' serves " + path + ".");
        }
        if (!definition.status().accceptsNewInstances()) {
            throw new Refused(HttpStatus.CONFLICT, "Workflow '" + workflowId + "' is " + definition.status() + " and accepts no new processes.");
        }
        var trigger = match.trigger();
        var api = trigger.api();
        var caller = authorize(api, request, workflowId + "/" + trigger.id());

        var context = requestContext(api, request, match.pathParams());
        var idempotencyKey = request.getHeader("Idempotency-Key");
        context.put("idempotencyKey", idempotencyKey);
        String businessKey;
        Map<String, String> variables;
        try {
            businessKey = InboundEvents.text(trigger.businessKey(), context);
            variables = InboundEvents.variables(trigger.variables(), context);
        } catch (Templates.TemplateException e) {
            throw new Refused(HttpStatus.BAD_REQUEST, "The request does not fit trigger '" + trigger.id() + "': " + e.getMessage());
        }
        if (businessKey == null && idempotencyKey != null && !idempotencyKey.isBlank()) {
            businessKey = workflowId + "-api-" + trigger.id() + "-" + sha256Hex(idempotencyKey).substring(0, 32);
        }
        log.info("OpenAPI trigger '{}' of workflow '{}': {} {} (business key {})", trigger.id(), workflowId,
                request.getMethod(), path, businessKey);
        return definition.isSyncInvocable()
                ? invoke(definition, trigger, idempotencyKey, businessKey, variables, caller, request.getHeader("Prefer"))
                : start(definition, businessKey, variables, caller);
    }

    private record Match(EventTrigger trigger, Map<String, String> pathParams) {
    }

    // ── Starting ─────────────────────────────────────────────────────────────────────────────────

    private ResponseEntity<?> start(WorkflowDefinition definition, String businessKey, Map<String, String> variables,
                                    AuthorizationContext caller) {
        var outcome = processes.start(definition.id(), businessKey, toVariables(variables), caller, null);
        var body = new LinkedHashMap<String, Object>();
        body.put("workflowId", definition.id());
        if (outcome.process() == null) {
            var flow = outcome.flowControl();
            body.put("flowControl", flow == null ? "held" : flow.outcome().text());
            body.put("businessKey", flow == null ? businessKey : flow.businessKey());
            return ResponseEntity.accepted().body(body);
        }
        body.put("processId", outcome.process().getId());
        body.put("businessKey", outcome.process().getBusinessKey());
        body.put("created", outcome.created());
        return ResponseEntity.accepted().location(URI.create("/workflow/api/processes/" + outcome.process().getId())).body(body);
    }

    private ResponseEntity<?> invoke(WorkflowDefinition definition, EventTrigger trigger, String idempotencyKey,
                                     String businessKey, Map<String, String> variables, AuthorizationContext caller,
                                     String prefer) {
        var service = sync.getIfAvailable();
        if (service == null) return start(definition, businessKey, variables, caller);
        var key = idempotencyKey != null && !idempotencyKey.isBlank() ? idempotencyKey
                : businessKey != null ? "openapi:" + businessKey : UUID.randomUUID().toString();
        SyncInvocationService.Started started;
        try {
            started = service.start(new SyncInvocationService.StartRequest(definition.id(), key, businessKey, variables,
                    waitOf(prefer), caller));
        } catch (SyncInvocationRejectedException e) {
            throw new Refused(HttpStatus.CONFLICT, e.getMessage());
        }
        SyncInvocationService.View view;
        try {
            view = service.await(started.invocation(), started.timeToWait())
                    .get(started.timeToWait().toMillis() + 5_000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            view = service.view(started.invocation());
        } catch (Exception e) {
            view = service.view(started.invocation());
        }
        var processId = started.invocation().processId();
        if (!view.replied()) {
            var body = new LinkedHashMap<String, Object>();
            body.put("workflowId", definition.id());
            body.put("processId", processId);
            body.put("invocationId", started.invocation().id());
            return ResponseEntity.accepted().location(URI.create("/workflow/api/processes/" + processId))
                    .header("Retry-After", "1").body(body);
        }
        var reply = view.reply();
        if (reply.isFailure()) {
            var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY,
                    "The process " + processId + " did not reply: " + reply.outcome() + (reply.error() == null ? "" : " — " + reply.error()));
            problem.setProperty("processId", processId);
            problem.setProperty("outcome", String.valueOf(reply.outcome()));
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
        }
        var response = trigger.api().get("response") instanceof Map<?, ?> r ? r : Map.of();
        int status = response.get("status") instanceof Number n ? n.intValue() : 200;
        if (reply.outcome() == ProcessReply.Outcome.COMPLETED_WITHOUT_REPLY || reply.payload() == null) {
            return ResponseEntity.status(status).header("EventConductor-Process-Id", processId).build();
        }
        JsonNode payload;
        try {
            payload = JSON.readTree(reply.payload());
        } catch (IOException e) {
            payload = JSON.getNodeFactory().textNode(reply.payload());
        }
        @SuppressWarnings("unchecked")
        var problems = OpenApiRequestValidator.problems((Map<String, Object>) trigger.api(), response.get("schema"), payload, "reply");
        if (!problems.isEmpty()) {
            log.warn("Process {} replied outside the response schema of {}: {}", processId, trigger.operationId(), problems);
            var problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY,
                    "The process replied, but not with what operation " + trigger.operationId() + " returns.");
            problem.setProperty("processId", processId);
            problem.setProperty("errors", problems);
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
        }
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .header("EventConductor-Process-Id", processId)
                // As text: the reply is already JSON, and the application's converter may be another Jackson.
                .body(payload.toString());
    }

    private static Duration waitOf(String prefer) {
        if (prefer == null) return null;
        var matcher = Pattern.compile("wait=(\\d+)").matcher(prefer);
        return matcher.find() ? Duration.ofSeconds(Long.parseLong(matcher.group(1))) : null;
    }

    private static List<Variable> toVariables(Map<String, String> variables) {
        var list = new ArrayList<Variable>();
        variables.forEach((name, value) -> list.add(new Variable(name, value)));
        return list;
    }

    // ── The request ──────────────────────────────────────────────────────────────────────────────

    /** {@code {a}}-style path params of {@code template} read from {@code path}, or null when it does not match. */
    static Map<String, String> matchPath(String template, String path) {
        var names = new ArrayList<String>();
        var regex = new StringBuilder("^");
        var matcher = PATH_PARAM.matcher(template);
        int last = 0;
        while (matcher.find()) {
            regex.append(Pattern.quote(template.substring(last, matcher.start()))).append("([^/]+)");
            names.add(matcher.group(1));
            last = matcher.end();
        }
        regex.append(Pattern.quote(template.substring(last))).append("/?$");
        var m = Pattern.compile(regex.toString()).matcher(path);
        if (!m.matches()) return null;
        var params = new LinkedHashMap<String, String>();
        for (int i = 0; i < names.size(); i++) params.put(names.get(i), URLDecoder.decode(m.group(i + 1), StandardCharsets.UTF_8));
        return params;
    }

    /** The request as templates read it, every declared parameter and the body checked against the operation. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> requestContext(Map<String, Object> api, HttpServletRequest request, Map<String, String> pathParams) {
        var problems = new ArrayList<String>();
        var path = new LinkedHashMap<String, Object>();
        var query = new LinkedHashMap<String, Object>();
        var headers = new LinkedHashMap<String, Object>();
        var cookies = new LinkedHashMap<String, String>();
        if (request.getCookies() != null) for (var c : request.getCookies()) cookies.put(c.getName(), c.getValue());
        var parameters = api.get("parameters") instanceof List<?> l ? l : List.of();
        for (var p : parameters) {
            var parameter = (Map<String, Object>) p;
            var name = String.valueOf(parameter.get("name"));
            var in = String.valueOf(parameter.get("in"));
            List<String> raw = switch (in) {
                case "path" -> pathParams.containsKey(name) ? List.of(pathParams.get(name)) : List.of();
                case "query" -> request.getParameterValues(name) == null ? List.of() : List.of(request.getParameterValues(name));
                case "header" -> java.util.Collections.list(request.getHeaders(name));
                case "cookie" -> cookies.containsKey(name) ? List.of(cookies.get(name)) : List.of();
                default -> List.of();
            };
            if (raw.isEmpty()) {
                if (Boolean.TRUE.equals(parameter.get("required"))) problems.add(in + " parameter '" + name + "' is required");
                continue;
            }
            var value = OpenApiRequestValidator.parameterValue(parameter.get("schema"), raw);
            problems.addAll(OpenApiRequestValidator.problems(api, parameter.get("schema"), value, in + "." + name));
            var plain = JSON.convertValue(value, Object.class);
            switch (in) {
                case "path" -> path.put(name, plain);
                case "query" -> query.put(name, plain);
                case "header" -> headers.put(name.toLowerCase(), plain);
                default -> { }
            }
        }
        Object body = null;
        var declared = api.get("requestBody") instanceof Map<?, ?> b ? (Map<String, Object>) b : null;
        var text = readBody(request);
        if (declared == null) {
            if (!text.isBlank()) problems.add("operation takes no request body");
        } else if (text.isBlank()) {
            if (Boolean.TRUE.equals(declared.get("required"))) problems.add("the request body is required");
        } else {
            var contentType = request.getContentType() == null ? "" : request.getContentType();
            var types = declared.get("contentTypes") instanceof List<?> t ? t : List.of();
            var accepted = types.stream().map(String::valueOf).anyMatch(t -> contentType.toLowerCase().startsWith(t.toLowerCase().split(";")[0]));
            if (!accepted) {
                throw new Refused(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Content-Type '" + contentType + "' is not one of " + types + ".");
            }
            if (OpenApiOperations.isJson(contentType.split(";")[0].trim())) {
                try {
                    var node = JSON.readTree(text);
                    problems.addAll(OpenApiRequestValidator.problems(api, declared.get("schema"), node, "body"));
                    body = JSON.convertValue(node, Object.class);
                } catch (IOException e) {
                    problems.add("the request body is not JSON");
                }
            } else {
                body = text;
            }
        }
        if (!problems.isEmpty()) {
            throw new Refused(HttpStatus.BAD_REQUEST, "The request does not fit the operation.", problems);
        }
        var context = new LinkedHashMap<String, Object>();
        context.put("path", path);
        context.put("query", query);
        context.put("headers", headers);
        context.put("body", body);
        context.put("data", body);
        return context;
    }

    private String readBody(HttpServletRequest request) {
        try (var in = request.getInputStream()) {
            var bytes = in.readNBytes(properties.getMaxBodyBytes() + 1);
            if (bytes.length > properties.getMaxBodyBytes()) {
                throw new Refused(HttpStatus.CONTENT_TOO_LARGE, "The request body is larger than " + properties.getMaxBodyBytes() + " bytes.");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new Refused(HttpStatus.BAD_REQUEST, "The request body could not be read.");
        }
    }

    // ── Security ─────────────────────────────────────────────────────────────────────────────────

    /**
     * Who the request starts the process as, once one of the operation's security requirements holds (all of its
     * schemes): an API key → the engine itself (as for event triggers); HTTP Basic / bearer / OAuth2 → the caller
     * the application authenticated, holding the requirement's scopes and {@code required-roles}.
     */
    @SuppressWarnings("unchecked")
    AuthorizationContext authorize(Map<String, Object> api, HttpServletRequest request, String endpoint) {
        var requirements = api.get("security") instanceof List<?> l ? (List<Map<String, Object>>) l : null;
        var schemes = api.get("securitySchemes") instanceof Map<?, ?> m ? (Map<String, Map<String, Object>>) m : Map.<String, Map<String, Object>>of();
        if (requirements == null || requirements.isEmpty() || requirements.stream().anyMatch(Map::isEmpty)) {
            if (properties.isAllowAnonymous()) {
                log.info("AUDIT openapi-trigger: {} started anonymously (workflow.openapi-triggers.allow-anonymous)", endpoint);
                return AuthorizationContext.SYSTEM;
            }
            throw new Refused(HttpStatus.UNAUTHORIZED, "This operation declares no security; the engine serves it"
                    + " without credentials only with workflow.openapi-triggers.allow-anonymous=true.");
        }
        var reasons = new ArrayList<String>();
        for (var requirement : requirements) {
            AuthorizationContext as = AuthorizationContext.SYSTEM;
            String who = null;
            boolean ok = true;
            for (var entry : requirement.entrySet()) {
                var scheme = schemes.getOrDefault(entry.getKey(), Map.of());
                var scopes = entry.getValue() instanceof List<?> s ? s.stream().map(String::valueOf).toList() : List.<String>of();
                if ("apiKey".equals(scheme.get("type"))) {
                    var name = String.valueOf(scheme.get("name"));
                    var key = switch (String.valueOf(scheme.get("in"))) {
                        case "header" -> request.getHeader(name);
                        case "query" -> request.getParameter(name);
                        default -> cookie(request, name);
                    };
                    var keyName = matchingKey(properties.getApiKeys(), key);
                    if (keyName == null) {
                        ok = false;
                        reasons.add("no valid API key in " + scheme.get("in") + " '" + name + "' (workflow.openapi-triggers.api-keys)");
                        break;
                    }
                    who = who == null ? "API key '" + keyName + "'" : who;
                } else {
                    var resolver = callers.getIfAvailable();
                    var caller = resolver == null ? null : resolver.current();
                    if (caller == null || caller.subject() == null) {
                        ok = false;
                        reasons.add(entry.getKey() + ": no authenticated caller (HTTP Basic or an OAuth2 bearer token the application accepts)");
                        break;
                    }
                    var roles = properties.getRequiredRoles() == null ? List.<String>of() : properties.getRequiredRoles();
                    var decision = FlowAuthorizationService.authorize(caller, scopes, roles);
                    if (!decision.allowed()) {
                        ok = false;
                        reasons.add(entry.getKey() + ": " + caller.subject() + " lacks scopes " + decision.missingScopes()
                                + " / roles " + decision.missingRoles());
                        break;
                    }
                    as = caller;
                    who = caller.subject();
                }
            }
            if (ok) {
                log.info("AUDIT openapi-trigger: {} started by {}", endpoint, who);
                return as;
            }
        }
        boolean anyCredential = reasons.stream().anyMatch(r -> r.contains("lacks"));
        throw new Refused(anyCredential ? HttpStatus.FORBIDDEN : HttpStatus.UNAUTHORIZED,
                "The request meets none of the operation's security requirements.", reasons);
    }

    private static String cookie(HttpServletRequest request, String name) {
        if (request.getCookies() == null) return null;
        for (var c : request.getCookies()) if (name.equals(c.getName())) return c.getValue();
        return null;
    }

    /** The name of the key {@code received} matches, compared in constant time over every key, or null. */
    static String matchingKey(Map<String, String> keys, String received) {
        if (received == null || received.isBlank() || keys == null || keys.isEmpty()) return null;
        byte[] raw = received.getBytes(StandardCharsets.UTF_8);
        byte[] hashed = sha256Hex(received).getBytes(StandardCharsets.UTF_8);
        String found = null;
        for (var entry : keys.entrySet()) {
            var expected = entry.getValue();
            if (expected == null || expected.isBlank()) continue;
            boolean match = expected.startsWith(SHA256_PREFIX)
                    ? MessageDigest.isEqual(expected.substring(SHA256_PREFIX.length()).trim().toLowerCase()
                            .getBytes(StandardCharsets.UTF_8), hashed)
                    : MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), raw);
            if (match && found == null) found = entry.getKey();
        }
        return found;
    }

    static String sha256Hex(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
