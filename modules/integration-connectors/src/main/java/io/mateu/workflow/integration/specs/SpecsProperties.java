package io.mateu.workflow.integration.specs;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the OpenAPI and AsyncAPI documents a definition refers to ({@code openapi:}, {@code asyncapi:}) are read
 * from, besides the definition's own folder and the documents an IDE test run attaches:
 * <pre>
 *   workflow:
 *     specs:
 *       directories: [/etc/eventconductor/specs]   # then classpath:specs/
 *       allow-urls: true                            # https URLs to public hosts
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.specs")
@Getter
@Setter
public class SpecsProperties {

    /** Directories a relative reference is also looked up in, after the definition's folder. */
    private List<String> directories = new ArrayList<>();

    /**
     * Whether a reference may be an https URL, fetched when the definition is imported (public hosts only, no
     * redirects to private addresses: the connector generator's fetch policy).
     */
    private boolean allowUrls = true;
}
