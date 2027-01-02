package dev.atlas.ledger.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

class CallerKeysTest {

    private static final String EDGE = "LEDGER_EDGE_API_PUBLIC_KEY";
    private static final String RECON = "LEDGER_RECON_PUBLIC_KEY";
    private static final String PAYMENTS = "LEDGER_PAYMENTS_PUBLIC_KEY";
    private static final String REPLACED = "LEDGER_PAYMENTS_DEV_PUBLIC_KEY";

    @Test
    void theListedDevelopmentKeysAreThoseOfDevEnv() throws IOException {
        var committed = Files.readAllLines(Path.of(System.getProperty("atlas.dev.env"))).stream()
                .filter(line -> line.matches("[A-Z_]+_PUBLIC_KEY=.*"))
                .map(line -> line.substring(line.indexOf('=') + 1))
                .toList();

        assertThat(CallerKeys.DEVELOPMENT_KEYS).containsExactlyInAnyOrderElementsOf(committed);
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "ci"})
    void aDevelopmentProfileTrustsTheDevelopmentKeys(String profile) {
        var keys = load(profile, Map.of(EDGE, development(0), PAYMENTS, development(1), RECON, newKey()));

        assertThat(keys).containsOnlyKeys("edge-api", "payments", "recon");
    }

    @ParameterizedTest
    @CsvSource({EDGE + ",0", EDGE + ",1", RECON + ",0", PAYMENTS + ",0", PAYMENTS + ",1"})
    void anotherProfileDoesNotStartWithADevelopmentKey(String name, int which) {
        var settings = new HashMap<>(Map.of(EDGE, newKey()));
        settings.put(name, development(which));

        assertThatThrownBy(() -> load("kind", settings))
                .hasMessageContaining(name)
                .hasMessageContaining("development key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "ci", "kind"})
    void slice4_aKeyOfPaymentsIsTrustedInEveryProfile(String profile) {
        var key = newKey();

        var keys = load(profile, Map.of(EDGE, newKey(), PAYMENTS, key));

        assertThat(Base64.getEncoder().encodeToString(((PublicKey) keys.get("payments")).getEncoded()))
                .isEqualTo(key);
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "ci", "kind"})
    void slice4_theReplacedVariableStopsTheStartAloneOrBesideTheNewOne(String profile) {
        var alone = Map.of(EDGE, newKey(), REPLACED, newKey());
        var both = Map.of(EDGE, newKey(), REPLACED, newKey(), PAYMENTS, newKey());

        assertThatThrownBy(() -> load(profile, alone))
                .hasMessageContaining(REPLACED)
                .hasMessageContaining(PAYMENTS);
        assertThatThrownBy(() -> load(profile, both)).hasMessageContaining(REPLACED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "prod", "Local"})
    void anUnsetOrUnknownProfileStopsTheStart(String profile) {
        assertThatThrownBy(() -> load(profile, Map.of(EDGE, newKey()))).hasMessageContaining("ATLAS_PROFILE");
    }

    @Test
    void aMissingKeyOfEdgeApiStopsTheStart() {
        assertThatThrownBy(() -> load("ci", Map.of())).hasMessageContaining(EDGE);
    }

    @ParameterizedTest
    @CsvSource({EDGE + ",!!", EDGE + ",bm90IGEga2V5", RECON + ",bm90IGEga2V5", PAYMENTS + ",bm90IGEga2V5"})
    void aMalformedKeyStopsTheStart(String name, String value) {
        var settings = new HashMap<>(Map.of(EDGE, newKey()));
        settings.put(name, value);

        assertThatThrownBy(() -> load("ci", settings)).hasMessageContaining(name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "ci", "kind"})
    void twoCallersWithOneKeyStopTheStart(String profile) {
        var key = newKey();

        assertThatThrownBy(() -> load(profile, Map.of(EDGE, key, RECON, key))).hasMessageContaining("same key");
        assertThatThrownBy(() -> load(profile, Map.of(EDGE, key, PAYMENTS, key)))
                .hasMessageContaining("same key");
    }

    /** These settings and no others: nothing of the machine that runs the test. */
    static Environment environment(Map<String, String> settings) {
        var environment = new StandardEnvironment();
        var sources = environment.getPropertySources();
        sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        sources.addFirst(new MapPropertySource("test", Map.copyOf(settings)));
        return environment;
    }

    private static Map<String, ?> load(String profile, Map<String, String> keys) {
        var settings = new HashMap<>(keys);
        settings.put("ATLAS_PROFILE", profile);
        return CallerKeys.from(environment(settings));
    }

    private static String development(int which) {
        return CallerKeys.DEVELOPMENT_KEYS.stream().sorted().toList().get(which);
    }

    private static String newKey() {
        try {
            var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
