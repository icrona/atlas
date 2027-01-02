package dev.atlas.libs.token;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class TokenTest {

    private static final long NOW = 1_800_000_000;
    private static final KeyPair PAIR = pair();
    private static final String CLAIMS = "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\"s\",\"role\":\"service\"";
    private static final String SCOPE = ",\"scope\":\"platform\"";
    private static final String TIMES = ",\"iat\":" + NOW + ",\"exp\":" + (NOW + 60);
    private static final String HEADER = "{\"alg\":\"EdDSA\"}";

    @Test
    void whatTheSignerSignsTheVerifierAccepts() throws Exception {
        var signer = new InternalTokenSigner("payments", PAIR.getPrivate(), at(NOW));
        var shop = UUID.randomUUID();

        assertThat(verifier(NOW).verify(signer.sign("ledger", "key-1", "marketplace_api", Optional.of(shop))))
                .isEqualTo(new InternalClaims("payments", "key-1", "marketplace_api", Optional.of(shop)));
        assertThat(verifier(NOW + 64).verify(signer.sign("ledger", "job", "service", Optional.empty())))
                .isEqualTo(new InternalClaims("payments", "job", "service", Optional.empty()));
        assertThatThrownBy(() -> verifier(NOW + 65).verify(signer.sign("ledger", "s", "service", Optional.empty())))
                .hasMessageContaining("expired");
    }

    @Test
    void aTokenForAnotherServiceIsRefused() {
        var token = new InternalTokenSigner("payments", PAIR.getPrivate(), at(NOW))
                .sign("payments", "s", "service", Optional.empty());

        assertThatThrownBy(() -> verifier(NOW).verify(token)).hasMessageContaining("audience is not ledger");
    }

    @ParameterizedTest
    @CsvSource({"-5, true", "-6, false", "64, true", "65, false"})
    void theLeewayIsFiveSeconds(long secondsAfterIssue, boolean accepted) {
        assertThat(accepted(NOW + secondsAfterIssue, sign(HEADER, CLAIMS + SCOPE + TIMES)))
                .isEqualTo(accepted);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                SCOPE + ",\"marketplace_id\":\"3f0c9c1e-2b7a-4d55-9a3c-1f2e3d4c5b6a\"",
                ",\"scope\":\"all\"",
                ",\"scope\":7",
                ",\"marketplace_id\":7",
                ",\"marketplace_id\":null",
                ",\"marketplace_id\":\"1-1-1-1-1\""
            })
    void theScopeIsOneOfTheTwo(String scope) {
        assertThat(accepted(NOW, sign(HEADER, CLAIMS + scope + TIMES))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\"aud\":\"ledger\",\"sub\":\"s\",\"role\":\"r\"",
                "\"iss\":\"recon\",\"aud\":\"ledger\",\"sub\":\"s\",\"role\":\"r\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"role\":\"r\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\" \",\"role\":\"r\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\"s\"",
                "\"iss\":\"payments\",\"aud\":\"ledger\",\"sub\":\"s\",\"role\":\"Ops Admin\""
            })
    void aMissingOrMalformedClaimIsRefused(String claims) {
        assertThat(accepted(NOW, sign(HEADER, claims + SCOPE + TIMES))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                ",\"exp\":1800000060",
                ",\"iat\":1800000000",
                ",\"iat\":1800000000,\"exp\":1800000061",
                ",\"iat\":1800000000,\"exp\":1800000000",
                ",\"iat\":-1,\"exp\":30",
                ",\"iat\":1800000000,\"exp\":253402300800",
                ",\"iat\":1800000000,\"exp\":1800000000.5",
                ",\"iat\":1800000000,\"exp\":1800000060,\"nbf\":1800000030"
            })
    void theTimesAreChecked(String times) {
        assertThat(accepted(NOW, sign(HEADER, CLAIMS + SCOPE + times))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"{\"alg\":\"none\"}", "{\"alg\":\"ES256\"}", "{\"alg\":\"EdDSA\",\"crit\":[\"x\"],\"x\":1}"})
    void anotherAlgorithmOrAnExtensionIsRefused(String header) {
        assertThat(accepted(NOW, sign(header, CLAIMS + SCOPE + TIMES))).isFalse();
    }

    @Test
    void onlyTheOneWayOfWritingATokenIsAccepted() {
        var token = sign(HEADER, CLAIMS + SCOPE + TIMES);

        assertThat(accepted(NOW, token)).isTrue();
        assertThat(accepted(NOW, token + "=")).isFalse();
        assertThat(accepted(NOW, token + ".x")).isFalse();
        assertThat(accepted(NOW, token.substring(0, token.lastIndexOf('.')))).isFalse();
        assertThat(accepted(NOW, "a".repeat(5000))).isFalse();
        // A wrong signature in the right form.
        assertThat(accepted(NOW, token.substring(0, token.lastIndexOf('.') + 1) + "AAAA"))
                .isFalse();
    }

    @Test
    void onlyADevelopmentProfileTrustsADevelopmentKey() {
        var key = PAIR.getPublic();
        var written = Base64.getEncoder().encodeToString(key.getEncoded());

        assertThat(TokenKeys.isDevelopment("local")).isTrue();
        assertThat(TokenKeys.isDevelopment("ci")).isTrue();
        assertThat(TokenKeys.isDevelopment("kind")).isFalse();
        assertThatThrownBy(() -> TokenKeys.isDevelopment("prod")).hasMessageContaining("ATLAS_PROFILE");
        TokenKeys.check("ci", Map.of("A_KEY", key), Set.of(written));
        TokenKeys.check("kind", Map.of("A_KEY", key), Set.of());
        assertThatThrownBy(() -> TokenKeys.check("kind", Map.of("A_KEY", key), Set.of(written)))
                .hasMessageContaining("A_KEY is a committed development key");
        assertThatThrownBy(() -> TokenKeys.check("ci", Map.of("A_KEY", key, "B_KEY", key), Set.of()))
                .hasMessageContaining("same key");
    }

    @Test
    void aKeyIsReadFromBase64() {
        var published = Base64.getEncoder().encodeToString(PAIR.getPublic().getEncoded());
        var secret = Base64.getEncoder().encodeToString(PAIR.getPrivate().getEncoded());

        assertThat(TokenKeys.publicKey("A_KEY", " " + published + "\n")).isEqualTo(PAIR.getPublic());
        assertThat(TokenKeys.privateKey("A_KEY", secret + "\n").getEncoded())
                .isEqualTo(PAIR.getPrivate().getEncoded());
        assertThatThrownBy(() -> TokenKeys.publicKey("A_KEY", "!!")).hasMessageContaining("A_KEY");
        assertThatThrownBy(() -> TokenKeys.privateKey("A_KEY", published))
                .hasMessageContaining("A_KEY")
                .hasNoCause();
    }

    private static boolean accepted(long now, String token) {
        try {
            assertThat(verifier(now).verify(token)).isNotNull();
            return true;
        } catch (TokenRefusedException e) {
            return false;
        }
    }

    private static InternalTokenVerifier verifier(long now) {
        return new InternalTokenVerifier("ledger", Map.of("payments", PAIR.getPublic()), at(now));
    }

    private static Clock at(long second) {
        return Clock.fixed(Instant.ofEpochSecond(second), ZoneOffset.UTC);
    }

    private static String sign(String header, String claims) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        var input = encoder.encodeToString(header.getBytes(StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(("{" + claims + "}").getBytes(StandardCharsets.UTF_8));
        return input + "." + encoder.encodeToString(signature(PAIR.getPrivate(), input));
    }

    private static byte[] signature(PrivateKey key, String input) {
        try {
            var signature = Signature.getInstance("Ed25519");
            signature.initSign(key);
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return signature.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static KeyPair pair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
