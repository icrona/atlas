package dev.atlas.ledger.config;

import static dev.atlas.ledger.config.RequiredSettings.require;

import dev.atlas.ledger.domain.Caller;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.core.env.Environment;

/**
 * The public keys of the services that call the ledger, one for each issuer, as base64 of the DER form (X.509). In this
 * milestone they come from the environment.
 */
final class CallerKeys {

    private static final Set<String> DEVELOPMENT_PROFILES = Set.of("local", "ci");

    /**
     * The public halves of the key pairs committed in {@code infra/compose/dev.env}. Their private halves are public, so
     * no other environment may trust one. {@code CallerKeysTest} fails when this list and the file differ.
     */
    static final Set<String> DEVELOPMENT_KEYS = Set.of(
            "MCowBQYDK2VwAyEAsK6Zl8jj7fw68oeNRRtmZmDJf8CvKtCc/vf7Clm2nPs=",
            "MCowBQYDK2VwAyEAOfwu8CWK5piOstWIeDpmM4x4OkGRQ6sJQDv7scOIlN0=");

    private CallerKeys() {}

    static Map<String, PublicKey> from(Environment environment) {
        var profile = require(environment, "ATLAS_PROFILE");
        boolean development = DEVELOPMENT_PROFILES.contains(profile);
        if (!development && !profile.equals("kind")) {
            throw new IllegalStateException("ATLAS_PROFILE must be local, ci or kind");
        }
        // By variable name, so that a refusal can say which one to change.
        var configured = new LinkedHashMap<String, PublicKey>();
        configured.put(
                "LEDGER_EDGE_API_PUBLIC_KEY",
                parse("LEDGER_EDGE_API_PUBLIC_KEY", require(environment, "LEDGER_EDGE_API_PUBLIC_KEY")));
        add(configured, "LEDGER_RECON_PUBLIC_KEY", environment.getProperty("LEDGER_RECON_PUBLIC_KEY"));
        add(configured, "LEDGER_PAYMENTS_DEV_PUBLIC_KEY", environment.getProperty("LEDGER_PAYMENTS_DEV_PUBLIC_KEY"));

        var seen = new HashMap<String, String>();
        configured.forEach((name, key) -> {
            var written = Base64.getEncoder().encodeToString(key.getEncoded());
            if (!development && DEVELOPMENT_KEYS.contains(written)) {
                throw new IllegalStateException(name + " is a committed development key: not in profile " + profile);
            }
            var other = seen.put(written, name);
            if (other != null) {
                throw new IllegalStateException(other + " and " + name + " are the same key: each caller has its own");
            }
        });

        var keys = new HashMap<String, PublicKey>();
        keys.put(Caller.EDGE_API, configured.get("LEDGER_EDGE_API_PUBLIC_KEY"));
        if (configured.containsKey("LEDGER_RECON_PUBLIC_KEY")) {
            keys.put(Caller.RECON, configured.get("LEDGER_RECON_PUBLIC_KEY"));
        }
        // The only key of payments there is yet is a development one.
        if (development && configured.containsKey("LEDGER_PAYMENTS_DEV_PUBLIC_KEY")) {
            keys.put(Caller.PAYMENTS, configured.get("LEDGER_PAYMENTS_DEV_PUBLIC_KEY"));
        }
        return keys;
    }

    private static void add(Map<String, PublicKey> configured, String name, String value) {
        if (value != null && !value.isBlank()) {
            configured.put(name, parse(name, value));
        }
    }

    private static PublicKey parse(String name, String value) {
        try {
            var der = Base64.getDecoder().decode(value.strip());
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            throw new IllegalStateException(name + " is not an Ed25519 public key in base64 DER", e);
        }
    }
}
