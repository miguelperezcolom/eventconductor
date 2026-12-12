package io.mateu.workflow.connectorgen;

import java.util.List;
import java.util.Map;

/**
 * A generated connector.
 *
 * @param id       the connector id (the file is {@code <id>.ecconnector})
 * @param document the connector, as the generic map {@code ConnectorRules} checks and the file holds
 * @param text     the {@code .ecconnector} file: a header of comments (where it came from, how to create its
 *                 credential, what was left out), then the YAML
 * @param notes    what the generator could not map or chose to leave out — also in the file's header
 */
public record GeneratedConnector(String id, Map<String, Object> document, String text, List<String> notes) {

    /** The file name: {@code <id>.ecconnector.yaml} (the bare {@code .ecconnector} still loads). */
    public String fileName() {
        return id + ".ecconnector.yaml";
    }
}
