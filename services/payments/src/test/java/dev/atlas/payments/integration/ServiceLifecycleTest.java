package dev.atlas.payments.integration;

import static dev.atlas.payments.integration.PaymentsHarness.assertFails;
import static dev.atlas.payments.integration.PaymentsHarness.marketplace;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.payments.adapter.out.ledger.GrpcLedger;
import dev.atlas.payments.config.PaymentsApplication;
import io.grpc.Status;
import java.io.IOException;
import java.security.Security;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ServiceLifecycleTest {

    // No database: the start stops before it needs one.
    @Test
    void slice4_aMissingValueStopsTheServiceAndTheMigrationAndNamesIt() {
        assertThatThrownBy(() -> PaymentsApplication.main(
                        new String[] {"--PAYMENTS_DB_URL=", "--PAYMENTS_GRPC_PORT=0", "--PAYMENTS_OPS_PORT=0"}))
                .hasStackTraceContaining("Missing required environment variable");
        assertThatThrownBy(() -> PaymentsApplication.main(new String[] {
                    "migrate",
                    "--PAYMENTS_DB_URL=jdbc:postgresql://localhost:1/payments",
                    "--PAYMENTS_DB_MIGRATOR_USER="
                }))
                .hasStackTraceContaining("Missing required environment variable PAYMENTS_DB_MIGRATOR_USER");
    }

    @Test
    void slice4_paymentsIsReadyWithoutTheLedgerAndFindsItAgain() throws Exception {
        try (var harness = PaymentsHarness.start()) {
            var port = harness.ledger.port();
            var ops = PaymentsUnderTest.opsPort(harness.payments);
            harness.ledger.close();

            assertThat(PaymentsUnderTest.get(ops, "/livez")).isEqualTo(200);
            assertThat(PaymentsUnderTest.get(ops, "/readyz")).isEqualTo(200);
            var request = marketplace(UUID.randomUUID(), 1, 1);
            assertFails(() -> harness.asOperator().registerMarketplace(request), Status.Code.UNAVAILABLE, null);
            // Long enough for gRPC's own wait between connections to pass 2 seconds.
            var end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (System.nanoTime() < end) {
                assertFails(() -> harness.asOperator().registerMarketplace(request), Status.Code.UNAVAILABLE, null);
                Thread.sleep(200);
            }

            try (var back = new FakeLedger(port)) {
                var since = System.nanoTime();
                while (true) {
                    try {
                        harness.asOperator().registerMarketplace(request);
                        break;
                    } catch (io.grpc.StatusRuntimeException e) {
                        Thread.sleep(100);
                    }
                    assertThat(System.nanoTime() - since)
                            .as("connected again within the wait and a margin")
                            .isLessThan(TimeUnit.SECONDS.toNanos(5));
                }
                assertThat(back.calls).hasSize(3);
            }
        }
    }

    @Test
    void slice4_aNameIsKeptForTwoSecondsAtMost() {
        try (var harness = PaymentsHarness.start()) {
            assertThat(harness.payments.getBean(GrpcLedger.class)).isNotNull();
            assertThat(Security.getProperty("networkaddress.cache.ttl")).isEqualTo("2");
            assertThat(System.getProperty("networkaddress.cache.ttl")).isEqualTo("2");
        }
    }

    @Test
    void slice4_withNoDatabaseThereIsNoReadiness() throws IOException, InterruptedException {
        try (var ledger = new FakeLedger();
                var database = PaymentsUnderTest.startDatabase();
                // Started, never migrated.
                var payments = PaymentsUnderTest.serve(database, ledger, List.of())) {
            assertThat(PaymentsUnderTest.get(PaymentsUnderTest.opsPort(payments), "/readyz"))
                    .isEqualTo(503);
        }
    }
}
