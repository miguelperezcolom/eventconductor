package io.mateu.workflow.integration.connectors;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.mateu.workflow.domain.aggregates.HttpCall;

import java.util.List;
import java.util.Map;

/**
 * One HTTP API, as an {@code .ecconnector} file describes it: where it is, which credentials it takes, and its
 * operations. Versioned like a task contract — several versions of one id coexist, and a step that names an
 * operation is pinned to one on import.
 *
 * @param id          lower-case, the first part of {@code operation: <id>/<operation>}
 * @param version     a whole number from 1; a change that alters a request or an output is a new version
 * @param title       for people (the graph shows {@code "<title> · <operation title>"})
 * @param baseUrl     the API's base URL; a step's {@code connection} replaces it (a proxy, a sandbox, a tenant)
 * @param auth        the credential types the API takes and the scopes it needs
 * @param operations  by name, in file order
 * @param source      where it was loaded from (not part of the file)
 */
@JsonIgnoreProperties(value = {"source"}, allowGetters = true)
public record Connector(String id, int version, String title, String description, String icon, String docs,
                       String baseUrl, Auth auth, Map<String, Operation> operations, String source) {

    /** {@code <id>@<version>}. */
    public String ref() {
        return id + "@" + version;
    }

    /** The title, or the id when there is none. */
    public String displayTitle() {
        return title == null || title.isBlank() ? id : title;
    }

    public Connector withSource(String newSource) {
        return new Connector(id, version, title, description, icon, docs, baseUrl, auth, operations, newSource);
    }

    /**
     * @param types  credential types the API takes: {@code basic}, {@code bearer}, {@code api-key},
     *               {@code oauth2-client-credentials}, {@code oauth2-authorization-code}
     * @param scopes OAuth2 scopes the operations need (informative, for whoever creates the credential)
     */
    public record Auth(List<String> types, List<String> scopes) {
    }

    /** One call the API offers: a request template over its inputs, and how to read the response. */
    public record Operation(String title, String description, String method, String path, Map<String, String> query,
                            Map<String, String> headers, Map<String, Input> input, Object body, String bodyTemplate,
                            Map<String, Output> output, List<Integer> successStatus, List<String> retryOn,
                            String errorWhen, Map<String, HttpCall.NamedError> errors) {

        public String displayTitle(String name) {
            return title == null || title.isBlank() ? name : title;
        }
    }

    /**
     * An operation's input.
     *
     * @param type     string, number, integer, boolean, object or array
     * @param required whether a step must give it
     * @param defaultValue the value when a step does not give it ({@code default} in the file)
     */
    public record Input(String type, Boolean required, String description,
                        @com.fasterxml.jackson.annotation.JsonProperty("default") Object defaultValue) {
    }

    /**
     * An operation's output.
     *
     * @param from a JEXL over {@code {status, headers, body}}
     */
    public record Output(String type, String from, String description) {
    }
}
