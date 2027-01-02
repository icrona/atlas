package dev.atlas.ledger.config;

import static dev.atlas.ledger.config.RequiredSettings.require;

import dev.atlas.ledger.domain.Caller;
import dev.atlas.libs.token.TokenKeys;
import java.security.PublicKey;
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

    /**
     * The public halves of the key pairs committed in {@code infra/compose/dev.env}. Their private halves are public, so
     * no other environment may trust one. {@code CallerKeysTest} fails when this list and the file differ.
     */
    static final Set<String> DEVELOPMENT_KEYS = Set.of(
            "MCowBQYDK2VwAyEAsK6Zl8jj7fw68oeNRRtmZmDJf8CvKtCc/vf7Clm2nPs=",
            "MCowBQYDK2VwAyEAOfwu8CWK5piOstWIeDpmM4x4OkGRQ6sJQDv7scOIlN0=");

    // Milestone 2 trusted a key of payments in local and ci only, under this name.
    private static final String REPLACED = "LEDGER_PAYMENTS_DEV_PUBLIC_KEY";

    private CallerKeys() {}

    static Map<String, PublicKey> from(Environment environment) {
        var profile = require(environment, "ATLAS_PROFILE");
        // Refused, not ignored: an ignored key would show only when payments is turned away.
        var replaced = environment.getProperty(REPLACED);
        if (replaced != null && !replaced.isBlank()) {
            throw new IllegalStateException(
                    REPLACED + " was replaced by LEDGER_PAYMENTS_PUBLIC_KEY: set that one only");
        }
        // By variable name, so that a refusal can say which one to change.
        var configured = new LinkedHashMap<String, PublicKey>();
        configured.put(
                "LEDGER_EDGE_API_PUBLIC_KEY",
                TokenKeys.publicKey("LEDGER_EDGE_API_PUBLIC_KEY", require(environment, "LEDGER_EDGE_API_PUBLIC_KEY")));
        add(configured, "LEDGER_RECON_PUBLIC_KEY", environment.getProperty("LEDGER_RECON_PUBLIC_KEY"));
        add(configured, "LEDGER_PAYMENTS_PUBLIC_KEY", environment.getProperty("LEDGER_PAYMENTS_PUBLIC_KEY"));
        TokenKeys.check(profile, configured, DEVELOPMENT_KEYS);

        var keys = new HashMap<String, PublicKey>();
        keys.put(Caller.EDGE_API, configured.get("LEDGER_EDGE_API_PUBLIC_KEY"));
        if (configured.containsKey("LEDGER_RECON_PUBLIC_KEY")) {
            keys.put(Caller.RECON, configured.get("LEDGER_RECON_PUBLIC_KEY"));
        }
        if (configured.containsKey("LEDGER_PAYMENTS_PUBLIC_KEY")) {
            keys.put(Caller.PAYMENTS, configured.get("LEDGER_PAYMENTS_PUBLIC_KEY"));
        }
        return keys;
    }

    private static void add(Map<String, PublicKey> configured, String name, String value) {
        if (value != null && !value.isBlank()) {
            configured.put(name, TokenKeys.publicKey(name, value));
        }
    }
}
