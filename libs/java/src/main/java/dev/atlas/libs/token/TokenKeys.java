package dev.atlas.libs.token;

import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * The keys of internal tokens, as base64 of their DER form, and the rules about development keys. A development key pair
 * is committed to the repository, so its private half is public: only a development profile may trust it. Each refusal
 * names the setting, so that it says which one to change.
 */
public final class TokenKeys {

    private static final Set<String> DEVELOPMENT_PROFILES = Set.of("local", "ci");

    private TokenKeys() {}

    /** Whether {@code profile} may trust development keys. Refuses a profile that is not known. */
    public static boolean isDevelopment(String profile) {
        if (DEVELOPMENT_PROFILES.contains(profile)) {
            return true;
        }
        if (!"kind".equals(profile)) {
            throw new IllegalStateException("ATLAS_PROFILE must be local, ci or kind");
        }
        return false;
    }

    /** An Ed25519 public key (X.509). */
    public static PublicKey publicKey(String name, String value) {
        try {
            var der = Base64.getDecoder().decode(value.strip());
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new IllegalStateException(name + " is not an Ed25519 public key in base64 DER", e);
        }
    }

    /** An Ed25519 private key (PKCS#8). The text of a refusal never holds the key. */
    public static PrivateKey privateKey(String name, String value) {
        try {
            var der = Base64.getDecoder().decode(value.strip());
            return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new IllegalStateException(name + " is not an Ed25519 private key in base64 DER");
        }
    }

    /**
     * Refuses a committed development key outside a development profile, and in every profile one key for two callers.
     * {@code byName} holds each configured key under its setting, {@code developmentKeys} the public development keys.
     */
    public static void check(String profile, Map<String, PublicKey> byName, Set<String> developmentKeys) {
        boolean development = isDevelopment(profile);
        var seen = new HashMap<String, String>();
        byName.forEach((name, key) -> {
            var written = Base64.getEncoder().encodeToString(key.getEncoded());
            if (!development && developmentKeys.contains(written)) {
                throw new IllegalStateException(name + " is a committed development key: not in profile " + profile);
            }
            var other = seen.put(written, name);
            if (other != null) {
                throw new IllegalStateException(other + " and " + name + " are the same key: each caller has its own");
            }
        });
    }
}
