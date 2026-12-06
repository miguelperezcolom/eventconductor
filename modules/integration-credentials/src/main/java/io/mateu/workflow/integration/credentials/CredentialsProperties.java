package io.mateu.workflow.integration.credentials;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <pre>
 *   workflow:
 *     credentials:
 *       master-key: ${CREDENTIALS_MASTER_KEY}   # 32 random bytes, base64 (openssl rand -base64 32)
 *       service-key: ${CREDENTIALS_SERVICE_KEY} # what standalone HTTP workers send as X-Service-Key
 *       persistence: auto                        # auto (jdbc when there is a data source) | jdbc | memory
 * </pre>
 * Without a master key the store is disabled: it lists nothing new, creates nothing, resolves nothing —
 * credentials are never kept in clear.
 */
@ConfigurationProperties(prefix = "workflow.credentials")
@Getter
@Setter
public class CredentialsProperties {

    /** Whether the store's beans are created at all. */
    private boolean enabled = true;

    /** The master key (base64, 32 bytes) data keys are wrapped with — key id {@code master}. */
    private String masterKey;

    /** Several master keys for rotation: id → base64; {@link #activeKey} names the one that wraps. */
    private Map<String, String> keys = new LinkedHashMap<>();

    private String activeKey;

    /**
     * What a standalone HTTP worker must send as {@code X-Service-Key} to the internal endpoint
     * ({@code /workflow/internal/credentials/{name}/access}). Empty: the endpoint answers 404.
     */
    private String serviceKey;

    /** {@code auto}, {@code jdbc} or {@code memory}. */
    private String persistence = "auto";
}
