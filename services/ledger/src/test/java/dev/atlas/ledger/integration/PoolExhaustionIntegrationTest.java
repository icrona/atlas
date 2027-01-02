package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.assertFails;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import io.grpc.Status;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** One connection for posting, held by work that ends only when the test lets it. */
class PoolExhaustionIntegrationTest {

    // Longer than the 250 ms of production (LedgerConfigTest), so that the one connection can be opened on a busy
    // machine.
    private static final Duration WAIT = Duration.ofSeconds(2);

    @Test
    void aCallThatFindsNoConnectionIsTurnedAwayAndTheInstanceStaysReady() throws Exception {
        try (var harness = PostingHarness.startWithConnections(1, WAIT)) {
            var seller = harness.open(UUID.randomUUID(), "SELLER_PENDING");
            var units = harness.ledger.getBean(PlatformUnitOfWork.class);
            var held = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var holder = CompletableFuture.runAsync(() -> units.execute(session -> {
                held.countDown();
                await(release);
                return null;
            }));
            try {
                assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
                var started = System.nanoTime();

                assertFails(() -> harness.balance(seller), Status.Code.RESOURCE_EXHAUSTED, "OVERLOADED");

                // It waited its time for the connection, which is still held.
                assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(WAIT.minusMillis(10));
                assertThat(holder).isNotDone();
                assertThat(LedgerUnderTest.get(LedgerUnderTest.opsPort(harness.ledger), "/readyz"))
                        .isEqualTo(200);
            } finally {
                release.countDown();
            }
            // The database ends a session left idle for 10 seconds, so on a very slow run the holder's commit fails.
            holder.handle((done, failure) -> done).get(30, TimeUnit.SECONDS);

            assertThat(harness.balance(seller)).isZero();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(60, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
