package dev.atlas.ledger.config;

import static dev.atlas.ledger.config.RequiredSettings.require;

import dev.atlas.ledger.domain.Caller;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.core.env.Environment;

/**
 * The public keys of the services that call the ledger, one for each issuer, as base64 of the DER form (X.509). In this
 * milestone they come from the environment.
 */
final class CallerKeys {

    // The committed development key of payments is public, so it must not open any other environment.
    private static final Set<String> DEVELOPMENT_PROFILES = Set.of("local", "ci");

    private CallerKeys() {}

    static Map<String, PublicKey> from(Environment environment) {
        var profile = require(environment, "ATLAS_PROFILE");
        if (!DEVELOPMENT_PROFILES.contains(profile) && !profile.equals("kind")) {
            throw new IllegalStateException("ATLAS_PROFILE must be local, ci or kind");
        }
        var keys = new HashMap<String, PublicKey>();
        keys.put(
                Caller.EDGE_API,
                parse("LEDGER_EDGE_API_PUBLIC_KEY", require(environment, "LEDGER_EDGE_API_PUBLIC_KEY")));
        var recon = environment.getProperty("LEDGER_RECON_PUBLIC_KEY");
        if (recon != null && !recon.isBlank()) {
            keys.put(Caller.RECON, parse("LEDGER_RECON_PUBLIC_KEY", recon));
        }
        var payments = environment.getProperty("LEDGER_PAYMENTS_DEV_PUBLIC_KEY");
        if (DEVELOPMENT_PROFILES.contains(profile) && payments != null && !payments.isBlank()) {
            keys.put(Caller.PAYMENTS, parse("LEDGER_PAYMENTS_DEV_PUBLIC_KEY", payments));
        }
        return keys;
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
