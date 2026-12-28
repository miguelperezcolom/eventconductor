package io.mateu.workflow.domain.aggregates;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What an {@code HTTP_CALL} step calls. Carried in the {@code .ec} file as the step's {@code http}
 * block. Every string that is a template ({@code url}, {@code path}, query and header values, the
 * body) is rendered by the engine from the process state before the task is dispatched; the call itself
 * is made by the built-in {@code http-call} worker task.
 *
 * @param connection    a named connection ({@code workflow.http.connections.<name>}): base URL, auth, timeouts
 * @param method        GET, POST, PUT, PATCH, DELETE or HEAD
 * @param url           an absolute URL (template) — instead of {@code connection}; subject to the host allowlist
 * @param path          with a connection: the path (template) under its base URL
 * @param query         query parameters (values are templates)
 * @param headers       request headers (values are templates; never secrets)
 * @param body          a structured body template (sent as JSON)
 * @param bodyTemplate  a text body template (sent as is; set {@code Content-Type} in {@code headers})
 * @param successStatus the statuses that complete the step; default any 2xx
 * @param output        process variable → JEXL over {@code {status, headers, body}} (body parsed when JSON)
 * @param auth          a named auth profile ({@code workflow.http.auth.<name>}), or an inline block whose
 *                      credentials are {@code ${secret:NAME}} references only
 * @param retryOn       which failures the step's {@code retries} apply to: {@code 5xx}, {@code 4xx},
 *                      {@code io}, {@code connect} (the part of {@code io} where the request was not sent), or
 *                      specific codes; default {@code [5xx, io]}
 * @param errorWhen     a JEXL over {@code {status, headers, body}} that fails a response the status accepted
 *                      (an API that answers {@code 200} with {@code ok: false}); final, code {@code HTTP_ERROR}
 * @param errors        named errors, checked in order on every response before the status: the first whose
 *                      {@code when} holds fails the step with its name as the error code, retried only when it
 *                      says {@code retryable: true}
 * @param operation     a connector operation ({@code <connector>[@<version>]/<operation>}): expanded at import by
 *                      the connectors module into the fields above, and pinned to a version; kept for display
 * @param operationTitle set by that expansion: {@code "<connector title> · <operation title>"}, for the graph
 * @param input         named values rendered from the process first; when present the request's templates
 *                      ({@code url}, {@code path}, query, headers, body) are rendered over them <em>only</em> —
 *                      the shape a connector operation expands to. An input that renders to null leaves its
 *                      body member, query parameter or header out of the request.
 */
public record HttpCall(
        String connection,
        String method,
        String url,
        String path,
        Map<String, String> query,
        Map<String, String> headers,
        Object body,
        String bodyTemplate,
        List<Integer> successStatus,
        Map<String, String> output,
        Object auth,
        List<String> retryOn,
        String errorWhen,
        Map<String, NamedError> errors,
        String operation,
        String operationTitle,
        Map<String, Object> input
) {

    @com.fasterxml.jackson.annotation.JsonCreator
    public HttpCall {
    }

    /** The request as it was before connectors and named errors existed. */
    public HttpCall(String connection, String method, String url, String path, Map<String, String> query,
                    Map<String, String> headers, Object body, String bodyTemplate, List<Integer> successStatus,
                    Map<String, String> output, Object auth, List<String> retryOn) {
        this(connection, method, url, path, query, headers, body, bodyTemplate, successStatus, output, auth, retryOn,
                null, null, null, null, null);
    }

    /**
     * A response that fails the step under its own name.
     *
     * @param when      JEXL over {@code {status, headers, body}}
     * @param retryable whether the step's {@code retries} apply; default no
     */
    public record NamedError(String when, Boolean retryable) {
    }

    public static final Set<String> METHODS = io.mateu.workflow.analysis.HttpCallRules.METHODS;
}
