package dev.atlas.payments.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class CallerKeysTest {

    private static final String EDGE = "PAYMENTS_EDGE_API_PUBLIC_KEY";
    private static final String SIGNING = "PAYMENTS_TOKEN_PRIVATE_KEY";

    @Test
    void slice4_theListedDevelopmentKeysAreThoseOfDevEnv() throws IOException {
        var committed = devEnv().stream()
                .filter(line -> line.matches("[A-Z_]+_PUBLIC_KEY=.*"))
                .map(CallerKeysTest::value)
                .toList();

        assertThat(CallerKeys.DEVELOPMENT_KEYS).containsExactlyInAnyOrderElementsOf(committed);
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "ci"})
    void slice4_aDevelopmentProfileTrustsAndSignsWithTheDevelopmentKeys(String profile) throws IOException {
        var environment = environment(Map.of(
                "ATLAS_PROFILE",
                profile,
                EDGE,
                dev("LEDGER_EDGE_API_PUBLIC_KEY"),
                SIGNING,
                dev("PAYMENTS_DEV_TOKEN_PRIVATE_KEY")));

        assertThat(CallerKeys.from(environment)).containsOnlyKeys("edge-api");
        assertThat(CallerKeys.signingKey(environment)).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAYMENTS_DEV_TOKEN_PRIVATE_KEY", "EDGE_API_TOKEN_PRIVATE_KEY"})
    void slice4_anotherProfileDoesNotSignWithACommittedKey(String name) throws IOException {
        var environment = environment(Map.of("ATLAS_PROFILE", "kind", SIGNING, dev(name)));

        assertThatThrownBy(() -> CallerKeys.signingKey(environment))
                .hasMessageContaining(SIGNING)
                .hasMessageContaining("development key")
                .message()
                .doesNotContain(dev(name));
    }

    @Test
    void slice4_anotherProfileDoesNotTrustADevelopmentKey() throws IOException {
        var environment = environment(Map.of("ATLAS_PROFILE", "kind", EDGE, dev("LEDGER_EDGE_API_PUBLIC_KEY")));

        assertThatThrownBy(() -> CallerKeys.from(environment))
                .hasMessageContaining(EDGE)
                .hasMessageContaining("development key");
    }

    @Test
    void slice4_anotherProfileTakesItsOwnKeys() {
        var pair = newPair();
        var environment = environment(Map.of(
                "ATLAS_PROFILE",
                "kind",
                EDGE,
                base64(newPair().getPublic().getEncoded()),
                SIGNING,
                base64(pair.getPrivate().getEncoded())));

        assertThat(CallerKeys.from(environment)).containsOnlyKeys("edge-api");
        assertThat(CallerKeys.signingKey(environment)).isEqualTo(pair.getPrivate());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ATLAS_PROFILE", EDGE, SIGNING})
    void slice4_aMissingSettingStopsTheStartAndNamesIt(String missing) {
        var pair = newPair();
        var settings = new HashMap<>(Map.of(
                "ATLAS_PROFILE",
                "ci",
                EDGE,
                base64(pair.getPublic().getEncoded()),
                SIGNING,
                base64(pair.getPrivate().getEncoded())));
        settings.remove(missing);
        var environment = environment(settings);

        assertThatThrownBy(() -> {
                    CallerKeys.from(environment);
                    CallerKeys.signingKey(environment);
                })
                .hasMessageContaining(missing);
    }

    @ParameterizedTest
    @ValueSource(strings = {EDGE, SIGNING})
    void slice4_aMalformedKeyStopsTheStart(String name) {
        var environment = environment(Map.of("ATLAS_PROFILE", "ci", name, "bm90IGEga2V5"));

        assertThatThrownBy(() -> {
                    if (name.equals(EDGE)) {
                        CallerKeys.from(environment);
                    } else {
                        CallerKeys.signingKey(environment);
                    }
                })
                .hasMessageContaining(name);
    }

    /** These settings and no others: nothing of the machine that runs the test. */
    private static Environment environment(Map<String, String> settings) {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.addFirst(new MapPropertySource("test", Map.copyOf(settings)));
        return environment;
    }

    private static List<String> devEnv() throws IOException {
        return Files.readAllLines(Path.of(System.getProperty("atlas.dev.env")));
    }

    private static String dev(String name) throws IOException {
        return devEnv().stream()
                .filter(line -> line.startsWith(name + "="))
                .map(CallerKeysTest::value)
                .findFirst()
                .orElseThrow();
    }

    private static String value(String line) {
        return line.substring(line.indexOf('=') + 1);
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static KeyPair newPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
