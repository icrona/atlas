package dev.atlas.ledger.adapter.in.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TokenVerifierTest {

    // What edge-api's TestTheTokenIsTheOneTheLedgerAccepts signs with the development key of dev.env.
    private static final String FROM_EDGE_API =
            "eyJhbGciOiJFZERTQSIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJlZGdlLWFwaSIsImF1ZCI6ImxlZGdlciIsInN1YiI6ImRldi1yb3V0ZSIsInJvbGUiOiJvcHNfYWRtaW4iLCJzY29wZSI6InBsYXRmb3JtIiwiaWF0IjoxODAwMDAwMDAwLCJleHAiOjE4MDAwMDAwNjB9.uwc1rjqzmNDA5fN8dNWvwXVeCN8yEKNVjpdilW3vbnZGTshTxSy1vTVGu580XKY1g3LRth1P0XCdzg2IkhPlCw";

    private static final long NOW = 1_800_000_000;
    private static final String SHOP = "3f0c9c1e-2b7a-4d55-9a3c-1f2e3d4c5b6a";
    private static final String CLAIMS =
            "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\"s\",\"role\":\"marketplace_api\"";
    private static final String TIMES = "\"iat\":" + NOW + ",\"exp\":" + (NOW + 60);
    private static final PrivateKey KEY;
    private static final PublicKey PUBLIC_KEY;

    static {
        try {
            var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            KEY = pair.getPrivate();
            PUBLIC_KEY = pair.getPublic();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void aTokenOfEdgeApiIsAccepted() throws Exception {
        var der = Base64.getDecoder()
                .decode(Files.readAllLines(Path.of(System.getProperty("atlas.dev.env"))).stream()
                        .filter(line -> line.startsWith("LEDGER_EDGE_API_PUBLIC_KEY="))
                        .map(line -> line.substring(line.indexOf('=') + 1))
                        .findFirst()
                        .orElseThrow(() -> new IOException("No key in dev.env")));
        var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));

        var identity = verifier(Map.of("edge-api", key), NOW + 10).verify(FROM_EDGE_API);

        assertThat(identity).isEqualTo(new TokenIdentity("edge-api", "dev-route", "ops_admin", Optional.empty()));
    }

    // 5 seconds of leeway (architecture, section 7.2): on the expiry, and on a token from a clock that is ahead.
    @ParameterizedTest
    @CsvSource({"-5, true", "-6, false", "64, true", "65, false"})
    void theLeewayIsFiveSeconds(long secondsAfterIssue, boolean accepted) {
        var verifier = verifier(Map.of("payments", PUBLIC_KEY), NOW + secondsAfterIssue);
        var token = token("{" + CLAIMS + ",\"scope\":\"platform\"," + TIMES + "}");

        if (accepted) {
            assertThat(catching(verifier, token)).isEmpty();
        } else {
            assertThat(catching(verifier, token)).isPresent();
        }
    }

    @Test
    void aMarketplaceTokenNamesItsMarketplace() throws Exception {
        var identity = verifier(Map.of("payments", PUBLIC_KEY), NOW)
                .verify(token("{" + CLAIMS + ",\"marketplace_id\":\"" + SHOP + "\"," + TIMES + "}"));

        assertThat(identity.marketplaceId())
                .map(Object::toString)
                .get()
                .asString()
                .contains(SHOP);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                // No scope and no marketplace, both, or either one malformed.
                "",
                ",\"scope\":\"platform\",\"marketplace_id\":\"" + SHOP + "\"",
                ",\"scope\":\"all\"",
                ",\"scope\":7",
                ",\"marketplace_id\":\"shop\"",
                ",\"marketplace_id\":\"1-1-1-1-1\""
            })
    void theScopeIsOneOfTheTwo(String scope) {
        assertRefused("{" + CLAIMS + scope + "," + TIMES + "}");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"aud\":\"ledger\",\"sub\":\"s\",\"role\":\"r\"",
                "\"iss\":\"payments\",\"sub\":\"s\",\"role\":\"r\"",
                "\"iss\":\"payments\",\"aud\":[\"ledger\",\"payments\"],\"sub\":\"s\",\"role\":\"r\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"role\":\"r\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\" \",\"role\":\"r\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\"s\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\"s\",\"role\":\"Ops Admin\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\"s\",\"role\":[\"ops_admin\"]"
            })
    void aMissingOrMalformedClaimIsRefused(String claims) {
        assertRefused("{" + claims + ",\"scope\":\"platform\"," + TIMES + "}");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"exp\":1800000060",
                "\"iat\":1800000000",
                "\"iat\":1800000000,\"exp\":1800000061",
                "\"iat\":1800000000,\"exp\":1800000000",
                "\"iat\":1800000000,\"exp\":\"later\"",
                "\"iat\":1800000000,\"exp\":1800000060,\"nbf\":1800000030"
            })
    void theTimesAreChecked(String times) {
        assertRefused("{" + CLAIMS + ",\"scope\":\"platform\"," + times + "}");
    }

    // The header chooses nothing. Each of these is signed correctly with the right key.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "{\"alg\":\"none\"}",
                "{\"alg\":\"HS256\"}",
                "{\"alg\":\"ES256\"}",
                "{\"alg\":\"Ed25519\"}",
                "{\"alg\":\"EdDSA\",\"crit\":[\"x\"],\"x\":1}"
            })
    void anotherAlgorithmOrAnExtensionIsRefused(String header) {
        var claims = "{" + CLAIMS + ",\"scope\":\"platform\"," + TIMES + "}";

        assertThat(catching(verifier(Map.of("payments", PUBLIC_KEY), NOW), sign(header, claims)))
                .isPresent();
    }

    private static void assertRefused(String claims) {
        assertThatThrownBy(() -> verifier(Map.of("payments", PUBLIC_KEY), NOW).verify(token(claims)))
                .isInstanceOf(InvalidTokenException.class);
    }

    private static Optional<InvalidTokenException> catching(TokenVerifier verifier, String token) {
        try {
            verifier.verify(token);
            return Optional.empty();
        } catch (InvalidTokenException e) {
            return Optional.of(e);
        }
    }

    private static TokenVerifier verifier(Map<String, PublicKey> keys, long now) {
        return new TokenVerifier(keys, Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC));
    }

    private static String token(String claims) {
        return sign("{\"alg\":\"EdDSA\"}", claims);
    }

    private static String sign(String header, String claims) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        var input = encoder.encodeToString(header.getBytes()) + "." + encoder.encodeToString(claims.getBytes());
        try {
            var signature = Signature.getInstance("Ed25519");
            signature.initSign(KEY);
            signature.update(input.getBytes());
            return input + "." + encoder.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
