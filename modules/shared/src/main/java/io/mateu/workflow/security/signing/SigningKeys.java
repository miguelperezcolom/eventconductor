package io.mateu.workflow.security.signing;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;

import java.security.KeyFactory;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The private keys something signs with (the engine, a producer, a worker): the first signs, all are published, so
 * a rotation is "add the new key second, move it first, drop the old one once what it signed has expired".
 *
 * <p>Keys are PKCS#8 PEM, RSA (RS256) or EC P-256 (ES256). With none configured, {@link #generated()} makes an EC
 * key in memory: for development only — it changes on every restart and differs per replica.
 */
public final class SigningKeys {

    private final List<JWK> keys;

    private SigningKeys(List<JWK> keys) {
        if (keys.isEmpty()) {
            throw new IllegalArgumentException("At least one signing key");
        }
        this.keys = List.copyOf(keys);
    }

    /** A fresh EC P-256 key held in memory. */
    public static SigningKeys generated() {
        try {
            return new SigningKeys(List.of(new ECKeyGenerator(Curve.P_256).keyID("gen-" + UUID.randomUUID())
                    .generate()));
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot generate a signing key", e);
        }
    }

    /** Keys by id ({@code kid -> PKCS#8 PEM}), in order: the first signs. */
    public static SigningKeys fromPem(Map<String, String> pemByKid) {
        var keys = new ArrayList<JWK>();
        pemByKid.forEach((kid, pem) -> keys.add(fromPem(kid, pem)));
        return new SigningKeys(keys);
    }

    /** Configured keys when there are any, a generated one otherwise. */
    public static SigningKeys configuredOrGenerated(Map<String, String> pemByKid) {
        return pemByKid == null || pemByKid.isEmpty() ? generated() : fromPem(pemByKid);
    }

    static JWK fromPem(String kid, String pem) {
        var body = pem.replaceAll("-----(BEGIN|END) [A-Z ]+-----", "").replaceAll("\\s", "");
        var der = Base64.getDecoder().decode(body);
        var spec = new PKCS8EncodedKeySpec(der);
        try {
            var rsa = (RSAPrivateCrtKey) KeyFactory.getInstance("RSA").generatePrivate(spec);
            var pub = (java.security.interfaces.RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent()));
            return new RSAKey.Builder(pub).privateKey(rsa).keyID(kid).algorithm(JWSAlgorithm.RS256).build();
        } catch (Exception notRsa) {
            try {
                var ec = (ECPrivateKey) KeyFactory.getInstance("EC").generatePrivate(spec);
                var params = ec.getParams();
                var curve = Curve.forECParameterSpec(params);
                if (curve == null) throw new IllegalArgumentException("Unsupported EC curve for key " + kid);
                var point = ECPointMath.publicPoint(ec);
                var pub = (java.security.interfaces.ECPublicKey) KeyFactory.getInstance("EC")
                        .generatePublic(new ECPublicKeySpec(point, params));
                return new ECKey.Builder(curve, pub).privateKey(ec).keyID(kid).algorithm(JWSAlgorithm.ES256).build();
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalArgumentException("Signing key " + kid + " is neither an RSA nor an EC PKCS#8 key", e);
            }
        }
    }

    /** The key that signs. */
    public JWK current() {
        return keys.getFirst();
    }

    /** The algorithm the current key signs with. */
    public JWSAlgorithm algorithm() {
        return current() instanceof RSAKey ? JWSAlgorithm.RS256 : JWSAlgorithm.ES256;
    }

    JWSSigner signer() {
        try {
            var key = current();
            return key instanceof RSAKey rsa ? new RSASSASigner(rsa) : new ECDSASigner((ECKey) key);
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot sign with key " + current().getKeyID(), e);
        }
    }

    /** Every key, public parts only: what a JWKS endpoint serves. */
    public JWKSet publicJwks() {
        return new JWKSet(keys.stream().map(JWK::toPublicJWK).toList());
    }
}
