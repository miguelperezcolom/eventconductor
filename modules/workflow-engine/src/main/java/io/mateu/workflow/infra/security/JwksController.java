package io.mateu.workflow.infra.security;

import io.mateu.workflow.security.signing.SigningKeys;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The engine's public signing keys, as a JWKS: what a consumer of anything the engine signs verifies against —
 * producer envelopes the engine sends itself, the task assertions workers check, the subject tokens an identity
 * provider accepts for token exchange. Public keys only, so no authentication.
 */
@RestController
public class JwksController {

    private final SigningKeys keys;

    public JwksController(SigningKeys keys) {
        this.keys = keys;
    }

    @GetMapping(value = "/workflow/.well-known/jwks.json", produces = "application/json")
    public Map<String, Object> jwks() {
        return keys.publicJwks().toJSONObject();
    }
}
