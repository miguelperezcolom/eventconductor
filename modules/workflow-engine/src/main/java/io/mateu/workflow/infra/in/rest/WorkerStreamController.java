package io.mateu.workflow.infra.in.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.httpworkers.HttpTask;
import io.mateu.workflow.application.httpworkers.HttpTaskException;
import io.mateu.workflow.application.httpworkers.HttpTaskStreams;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.HttpWorkersSseProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Task streams (2.50): the HTTP worker API's long-poll, pushed. A worker opens
 *
 * <pre>
 *   GET /workflow/api/workers/stream?workerId=py-1&amp;topics=payments,refunds&amp;maxTasks=4&amp;leaseMs=60000
 *   Accept: text/event-stream
 *
 *   event: open    data: {"streamId":"s-1","maxTasks":4,"keepaliveMs":15000}
 *   event: task    data: {one element of /activate's "tasks"}         id: the task id
 *   event: ping    data:                                               every keepalive while idle
 * </pre>
 *
 * and answers each task with the usual {@code /tasks/{id}/complete|fail|heartbeat|inject}. Tasks are
 * leased exactly as {@code /activate} leases them, and the stream never holds more than {@code maxTasks}
 * unanswered (see {@link HttpTaskStreams}). Credentials as every worker endpoint: a worker key of
 * {@code workflow.workers.http.api-keys}, or what the engine API accepts. The engine ends a stream after
 * {@code workflow.workers.http.sse.max-duration}; the worker reconnects.
 *
 * <p>Statuses before the stream starts: 400 no workerId or topics, 401 no valid credential, 429 too many
 * streams (or the node is shutting down: 503), both with {@code Retry-After}.
 */
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "workflow.workers.http.enabled", havingValue = "true")
@ConditionalOnProperty(name = "workflow.workers.http.sse.enabled", havingValue = "true", matchIfMissing = true)
@RestController
@RequestMapping("/workflow/api/workers")
@Tag(name = "Workers", description = "Workers over HTTP: long-poll for tasks and answer them, in any language.")
@Slf4j
public class WorkerStreamController {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_ID_LENGTH = 255;
    private static final Duration MIN_LEASE = Duration.ofSeconds(1);

    private final HttpTaskStreams streams;
    private final HttpWorkersProperties properties;
    private final HttpWorkersSseProperties sse;
    private final MessageApiProperties apiProperties;

    public WorkerStreamController(HttpTaskStreams streams, HttpWorkersProperties properties,
                                  HttpWorkersSseProperties sse, MessageApiProperties apiProperties) {
        this.streams = streams;
        this.properties = properties;
        this.sse = sse;
        this.apiProperties = apiProperties;
    }

    @Operation(operationId = "streamTasks", summary = "Stream tasks (SSE)",
            description = "Pushes the tasks leased to the worker as Server-Sent Events (event: task, the JSON of one /activate task), never more than maxTasks unanswered; event: ping keeps it alive. Answer with the usual task endpoints.")
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@io.swagger.v3.oas.annotations.Parameter(hidden = true) @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                             @RequestParam(value = "workerId", required = false) String workerId,
                             @RequestParam(value = "topics", required = false) List<String> topicList,
                             @RequestParam(value = "maxTasks", required = false) Integer maxTasksParam,
                             @RequestParam(value = "leaseMs", required = false) Long leaseMs) {
        authorize(apiKey);
        if (workerId == null || workerId.isBlank() || workerId.length() > MAX_ID_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "workerId is required (at most " + MAX_ID_LENGTH + " characters).");
        }
        var topics = new LinkedHashSet<String>();
        if (topicList != null) {
            topicList.stream().filter(topic -> topic != null && !topic.isBlank()).map(String::trim).forEach(topics::add);
        }
        if (topics.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "topics is required: the step topics this worker serves (topics=a,b).");
        }
        var maxTasks = Math.max(1, Math.min(maxTasksParam == null ? 1 : maxTasksParam,
                Math.max(1, properties.getMaxTasks())));
        var lease = leaseOf(leaseMs);

        var maxDuration = sse.getMaxDuration();
        var emitter = new SseEmitter(maxDuration == null || maxDuration.isZero() || maxDuration.isNegative()
                ? 0L : maxDuration.toMillis());
        var stream = streams.open(workerId.trim(), topics, maxTasks, lease, new EmitterOutlet(emitter));
        emitter.onCompletion(stream::close);
        emitter.onTimeout(stream::close);
        emitter.onError(error -> stream.close());
        try {
            var open = new LinkedHashMap<String, Object>();
            open.put("streamId", stream.id());
            open.put("maxTasks", maxTasks);
            open.put("keepaliveMs", streams.settings().keepalive().toMillis());
            emitter.send(SseEmitter.event().name("open").data(JSON.writeValueAsString(open)));
        } catch (IOException | IllegalStateException e) {
            stream.close();
        }
        return emitter;
    }

    /**
     * {@code HEAD} would run {@link #stream} (Spring serves HEAD with the GET handler) and lease tasks into a response
     * nobody reads; a stream is opened with GET only.
     */
    @org.springframework.web.bind.annotation.RequestMapping(value = "/stream",
            method = org.springframework.web.bind.annotation.RequestMethod.HEAD)
    public ResponseEntity<Void> noHead() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).header("Allow", "GET").build();
    }

    @ExceptionHandler(HttpTaskException.class)
    ResponseEntity<ProblemDetail> onRefused(HttpTaskException e) {
        var status = e.reason() == HttpTaskException.Reason.OVERLOADED ? HttpStatus.TOO_MANY_REQUESTS
                : e.reason() == HttpTaskException.Reason.INVALID ? HttpStatus.BAD_REQUEST
                : HttpStatus.SERVICE_UNAVAILABLE;
        var problem = ProblemDetail.forStatusAndDetail(status, e.getMessage());
        problem.setProperty("reason", e.reason().name());
        var response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON);
        if (status != HttpStatus.BAD_REQUEST) {
            response = response.header("Retry-After", "1");
        }
        return response.body(problem);
    }

    /** The same rule as every worker endpoint: a worker credential, or what the engine API accepts. */
    private void authorize(String apiKey) {
        WorkerDoor.authorize(properties, apiProperties, apiKey, callerResolver, namespaceAccess);
    }

    /** Who is calling, and namespace isolation: absent in hand-built instances (tests), where nobody is judged. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.security.CallerResolver> callerResolver;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.NamespaceAccess> namespaceAccess;

    private Duration leaseOf(Long millis) {
        var asked = millis == null || millis <= 0 ? properties.getDefaultLease() : Duration.ofMillis(millis);
        var capped = asked.compareTo(properties.getMaxLease()) <= 0 ? asked : properties.getMaxLease();
        return capped.compareTo(MIN_LEASE) < 0 ? MIN_LEASE : capped;
    }

    /** A task as {@code /activate} hands it out: one element of its {@code tasks}. */
    static WorkerApiController.ActivatedTask toActivated(HttpTask task) {
        var variables = new LinkedHashMap<String, String>();
        task.variables().forEach(variable -> variables.put(variable.name(), variable.value()));
        return new WorkerApiController.ActivatedTask(task.id(), task.processId(), task.workflowDefinitionId(),
                task.stepId(), task.taskId(), task.topic(), variables, task.attempt(), task.deliveries(),
                task.leaseToken(), instant(task.leaseUntil()), task.initiator(), task.assertion(), task.initiatorToken());
    }

    private static String instant(LocalDateTime utc) {
        return utc == null ? null : utc.toInstant(ZoneOffset.UTC).toString();
    }

    /** The stream's events on the emitter; a closed emitter reads as a client that went away. */
    private record EmitterOutlet(SseEmitter emitter) implements HttpTaskStreams.Outlet {

        @Override
        public void task(HttpTask task) throws IOException {
            // Serialised here, on one line, so the event is well-formed whatever the converters' indentation.
            send(SseEmitter.event().name("task").id(task.id()).data(JSON.writeValueAsString(toActivated(task))));
        }

        @Override
        public void ping() throws IOException {
            send(SseEmitter.event().name("ping").data(""));
        }

        private void send(SseEmitter.SseEventBuilder event) throws IOException {
            try {
                emitter.send(event);
            } catch (IllegalStateException e) {
                throw new IOException("the stream is closed", e);
            }
        }

        @Override
        public void close() {
            try {
                emitter.complete();
            } catch (RuntimeException e) {
                log.trace("Completing a task stream failed", e);
            }
        }
    }
}
