package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.LedgerUnderTest.balanceOf;
import static dev.atlas.ledger.integration.LedgerUnderTest.get;
import static dev.atlas.ledger.integration.LedgerUnderTest.opsPort;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.contracts.ledger.v1.LedgerServiceGrpc;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class HealthIntegrationTest {

    @Test
    void livezStaysUpAndReadyzFailsWhenTheDatabaseIsStopped() throws IOException, InterruptedException {
        try (var database = LedgerUnderTest.startDatabase()) {
            LedgerUnderTest.migrate(database);
            // Short: a call waits this long for the database that is gone, and must be answered within its deadline.
            try (var ledger = LedgerUnderTest.serve(database, List.of("--LEDGER_DB_CONNECTION_WAIT_MS=1000"))) {
                var port = opsPort(ledger);
                assertThat(get(port, "/livez")).isEqualTo(200);
                assertThat(get(port, "/readyz")).isEqualTo(200);

                database.stop();

                assertThat(get(port, "/livez")).isEqualTo(200);
                assertThat(get(port, "/readyz")).isEqualTo(503);
                var channel = LedgerUnderTest.channel(ledger);
                try {
                    var stub = LedgerServiceGrpc.newBlockingStub(channel)
                            .withInterceptors(TestTokens.asTheRightCaller())
                            .withDeadlineAfter(20, TimeUnit.SECONDS);
                    assertThatThrownBy(() -> stub.getBalance(balanceOf(LedgerUnderTest.BANK_SAFEGUARDING_ID)))
                            .isInstanceOfSatisfying(
                                    StatusRuntimeException.class,
                                    e -> assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE));
                } finally {
                    channel.shutdownNow();
                }
            }
        }
    }

    @Test
    void readyzFailsUntilTheSchemaIsThere() throws IOException, InterruptedException {
        try (var database = LedgerUnderTest.startDatabase();
                var ledger = LedgerUnderTest.serve(database)) {
            var port = opsPort(ledger);
            assertThat(get(port, "/readyz")).isEqualTo(503);

            LedgerUnderTest.migrate(database);

            assertThat(get(port, "/readyz")).isEqualTo(200);
        }
    }
}
