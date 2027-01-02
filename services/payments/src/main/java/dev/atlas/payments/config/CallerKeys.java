package dev.atlas.payments.config;

import static dev.atlas.payments.config.RequiredSettings.require;

import dev.atlas.libs.token.TokenKeys;
import dev.atlas.payments.domain.Caller;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Map;
import java.util.Set;
import org.springframework.core.env.Environment;

/**
 * The keys of internal tokens: the public key of each service that calls payments, and the private key payments signs
 * its calls to the ledger with. Both come from the environment.
 */
final class CallerKeys {

    /**
     * The public halves of the key pairs committed in {@code infra/compose/dev.env}. Their private halves are public, so
     * no other environment may trust one or sign with one. {@code CallerKeysTest} fails when this list and the file
     * differ.
     */
    static final Set<String> DEVELOPMENT_KEYS = Set.of(
            "MCowBQYDK2VwAyEAsK6Zl8jj7fw68oeNRRtmZmDJf8CvKtCc/vf7Clm2nPs=",
            "MCowBQYDK2VwAyEAOfwu8CWK5piOstWIeDpmM4x4OkGRQ6sJQDv7scOIlN0=");

    private static final String EDGE_API = "PAYMENTS_EDGE_API_PUBLIC_KEY";
    private static final String SIGNING = "PAYMENTS_TOKEN_PRIVATE_KEY";

    private CallerKeys() {}

    static Map<String, PublicKey> from(Environment environment) {
        var profile = require(environment, "ATLAS_PROFILE");
        var edgeApi = TokenKeys.publicKey(EDGE_API, require(environment, "PAYMENTS_EDGE_API_PUBLIC_KEY"));
        TokenKeys.check(profile, Map.of(EDGE_API, edgeApi), DEVELOPMENT_KEYS);
        return Map.of(Caller.EDGE_API, edgeApi);
    }

    /** The key payments signs with. Outside {@code local} and {@code ci} the committed one is refused. */
    static PrivateKey signingKey(Environment environment) {
        var profile = require(environment, "ATLAS_PROFILE");
        var key = TokenKeys.privateKey(SIGNING, require(environment, "PAYMENTS_TOKEN_PRIVATE_KEY"));
        if (!TokenKeys.isDevelopment(profile)
                && DEVELOPMENT_KEYS.stream().anyMatch(publicKey -> signsFor(key, publicKey))) {
            throw new IllegalStateException(SIGNING + " is a committed development key: not in profile " + profile);
        }
        return key;
    }

    // A private key does not say which public key is its own, so a signature is tried against it.
    private static boolean signsFor(PrivateKey key, String publicKey) {
        var probe = "atlas".getBytes(StandardCharsets.US_ASCII);
        try {
            var signing = Signature.getInstance("Ed25519");
            signing.initSign(key);
            signing.update(probe);
            var verifying = Signature.getInstance("Ed25519");
            verifying.initVerify(TokenKeys.publicKey("a development key", publicKey));
            verifying.update(probe);
            return verifying.verify(signing.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(SIGNING + " cannot sign", e);
        }
    }
}
