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
 *                      {@code io}, or specific codes; default {@code [5xx, io]}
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
 * @param openapi       an OpenAPI document ({@code specs/rumbo.yaml}, relative to the definition's file, a spec
 *                      directory or the classpath; or an https URL) whose {@code operationId} this step calls:
 *                      expanded at import into the fields above, like a connector operation, and kept for display
 * @param operationId   with {@code openapi}: the operation to call
 * @param openapiSha256 set by that expansion: the SHA-256 of the document it was expanded from, so a changed
 *                      document is a new definition version and an unchanged one is not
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
        Map<String, Object> input,
        // Left out when absent, so a definition without them hashes as before and an upgrade mints no version.
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String openapi,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String operationId,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String openapiSha256
) {

    @com.fasterxml.jackson.annotation.JsonCreator
    public HttpCall {
    }

    /** A request with no OpenAPI reference: a plain call or a connector operation. */
    public HttpCall(String connection, String method, String url, String path, Map<String, String> query,
                    Map<String, String> headers, Object body, String bodyTemplate, List<Integer> successStatus,
                    Map<String, String> output, Object auth, List<String> retryOn, String errorWhen,
                    Map<String, NamedError> errors, String operation, String operationTitle, Map<String, Object> input) {
        this(connection, method, url, path, query, headers, body, bodyTemplate, successStatus, output, auth, retryOn,
                errorWhen, errors, operation, operationTitle, input, null, null, null);
    }

    /** This request as expanded from {@code openapi}: the reference kept, the document's hash pinned. */
    public HttpCall fromOpenApi(String document, String operation, String sha256, String title) {
        return new HttpCall(connection, method, url, path, query, headers, body, bodyTemplate, successStatus, output,
                auth, retryOn, errorWhen, errors, null, title, input, document, operation, sha256);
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
