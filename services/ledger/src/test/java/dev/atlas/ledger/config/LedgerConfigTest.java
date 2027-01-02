package dev.atlas.ledger.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LedgerConfigTest {

    // A reversal needs the table of V9. An instance that was ready without it would fail every one.
    @Test
    void theLowestSchemaVersionIsTheOneWithTheReversedEntries() {
        assertThat(LedgerConfig.LOWEST_SCHEMA_VERSION).isEqualTo(9);
    }

    // The architecture, section 7.3.
    @Test
    void aCallWaits250MillisecondsForAConnectionUnlessSetOtherwise() {
        assertThat(LedgerConfig.connectionWait(CallerKeysTest.environment(Map.of())))
                .isEqualTo(Duration.ofMillis(250));
        assertThat(LedgerConfig.connectionWait(
                        CallerKeysTest.environment(Map.of("LEDGER_DB_CONNECTION_WAIT_MS", "900"))))
                .isEqualTo(Duration.ofMillis(900));
    }
}
