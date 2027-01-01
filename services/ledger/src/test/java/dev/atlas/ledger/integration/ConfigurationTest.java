package dev.atlas.ledger.integration;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.ledger.config.LedgerApplication;
import org.junit.jupiter.api.Test;

/** No database: the start stops before it needs one. */
class ConfigurationTest {

    // A blank value counts as missing. It also keeps the test independent of the caller's environment.
    @Test
    void aMissingValueStopsTheServiceAndNamesIt() {
        assertThatThrownBy(() -> LedgerApplication.main(
                        new String[] {"--LEDGER_DB_URL=", "--LEDGER_GRPC_PORT=0", "--LEDGER_OPS_PORT=0"}))
                .hasStackTraceContaining("Missing required environment variable LEDGER_DB_URL");
    }

    @Test
    void aMissingValueStopsTheMigrationStepAndNamesIt() {
        assertThatThrownBy(() -> LedgerApplication.main(new String[] {
                    "migrate", "--LEDGER_DB_URL=jdbc:postgresql://localhost:1/ledger", "--LEDGER_DB_MIGRATOR_USER="
                }))
                .hasStackTraceContaining("Missing required environment variable LEDGER_DB_MIGRATOR_USER");
    }
}
