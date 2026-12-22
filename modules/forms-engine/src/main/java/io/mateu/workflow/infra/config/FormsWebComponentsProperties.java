package io.mateu.workflow.infra.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The web components a form may show ({@code forms.web-components.<tag>=<module url>}): custom element
 * name → the JavaScript module that defines it.
 *
 * <p>The operator's list, not the definition's: a form names only the tag of a {@code component}
 * element, and the script it loads is the one registered here — relative to this server
 * ({@code /components/star-rating.js}) or https. A tag that is not registered is not rendered. So who may
 * edit a form cannot make a task page load a script of their choosing.
 */
@ConfigurationProperties(prefix = "forms")
@Getter
@Setter
public class FormsWebComponentsProperties {

    /** Custom element name → the module url that defines it. Empty: no form shows a web component. */
    private Map<String, String> webComponents = new LinkedHashMap<>();
}
