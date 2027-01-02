package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.SUSPENSE;
import static dev.atlas.ledger.integration.PostingHarness.assertFails;
import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.Status;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** One connection for posting, held by a call that waits for a row. */
class PoolExhaustionIntegrationTest {

    @Test
    void aCallThatFindsNoConnectionIsTurnedAwayAndTheInstanceStaysReady() throws Exception {
        try (var harness = PostingHarness.startWithConnections(1)) {
            var shop = UUID.randomUUID();
            var seller = harness.open(shop, "SELLER_PENDING");
            var waiting = PostingHarness.request("suspense-assign", shop, debit(SUSPENSE, 1), credit(seller, 1))
                    .build();
            CompletableFuture<Status.Code> first;

            try (var connection = harness.connect(LedgerUnderTest.PLATFORM, LedgerUnderTest.PLATFORM_PASSWORD);
                    var statement = connection.createStatement()) {
                connection.setAutoCommit(false);
                statement.execute("SELECT * FROM ledger.accounts WHERE id = '" + SUSPENSE + "' FOR UPDATE");
                first = CompletableFuture.supplyAsync(() -> PostingHarness.failureOf(() -> harness.post(waiting))
                        .getStatus()
                        .getCode());
                harness.awaitALockWait();
                var started = System.nanoTime();

                assertFails(() -> harness.balance(seller), Status.Code.RESOURCE_EXHAUSTED, "OVERLOADED");

                // It waited its 250 ms, and did not sit out the lock timeout of the call that has the connection.
                assertThat(Duration.ofNanos(System.nanoTime() - started))
                        .isBetween(Duration.ofMillis(240), Duration.ofMillis(1_500));
                assertThat(LedgerUnderTest.get(LedgerUnderTest.opsPort(harness.ledger), "/readyz"))
                        .isEqualTo(200);
                assertThat(first).succeedsWithin(30, TimeUnit.SECONDS).isEqualTo(Status.Code.ABORTED);
                connection.rollback();
            }

            assertThat(harness.balance(seller)).isZero();
            harness.entry(waiting);
        }
    }
}
