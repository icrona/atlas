package dev.atlas.ledger.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.ledger.application.LedgerBusyException;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The lock on a bank reference's row on its own. In a posting the lock on the bank account hides it, so no test of
 * postings would notice if it were gone.
 */
class JooqBankMovementLockTest {

    @Test
    void aSecondTransactionWaitsForTheRowOfABankReference() throws Exception {
        try (var harness = PostingHarness.startWithConnections(2)) {
            var units = harness.ledger.getBean(PlatformUnitOfWork.class);
            // The row is there and committed, so the insert of the transactions below does not wait for anything.
            units.execute(session -> session.bankMovements().lockNet("ref-1"));
            var held = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var first = CompletableFuture.supplyAsync(() -> units.execute(session -> {
                long net = session.bankMovements().lockNet("ref-1");
                held.countDown();
                try {
                    assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return net;
            }));
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();

                assertThatThrownBy(() ->
                                units.execute(session -> session.bankMovements().lockNet("ref-1")))
                        .isInstanceOf(LedgerBusyException.class);
            } finally {
                release.countDown();
            }
            assertThat(first).succeedsWithin(30, TimeUnit.SECONDS).isEqualTo(0L);
        }
    }
}
