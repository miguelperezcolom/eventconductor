package io.mateu.workflow.integration.connectors;

import java.util.List;

/** A connector file that cannot be loaded, with every problem found in it. */
public class ConnectorException extends RuntimeException {

    private final List<String> problems;

    public ConnectorException(String location, List<String> problems) {
        super(location + ": " + String.join(" ", problems));
        this.problems = List.copyOf(problems);
    }

    public List<String> problems() {
        return problems;
    }
}
