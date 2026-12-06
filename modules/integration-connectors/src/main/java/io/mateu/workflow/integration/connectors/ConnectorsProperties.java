package io.mateu.workflow.integration.connectors;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * <pre>
 *   workflow:
 *     connectors:
 *       directories: [/etc/eventconductor/connectors]   # besides classpath:connectors/**
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.connectors")
@Getter
@Setter
public class ConnectorsProperties {

    /** Whether connectors are loaded and expanded at all. */
    private boolean enabled = true;

    /** Directories walked for {@code *.ecconnector} files, after the classpath's {@code connectors/**}. */
    private List<String> directories = new ArrayList<>();
}
