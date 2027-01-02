package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.payin;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/** The scheduled jobs as the service wires them, on short intervals. */
class ScheduledJobsIntegrationTest {

    private static final String DIFFERENCE = "atlas_trial_balance_difference_minor";
    private static final String LAST_RUN = "atlas_trial_balance_last_success_timestamp_seconds";
    private static final String MONTHS_AHEAD = "atlas_journal_partition_months_ahead";

    private static final List<String> FAST = List.of(
            "--LEDGER_TRIAL_BALANCE_INTERVAL=100ms",
            "--LEDGER_PARTITION_INTERVAL=1s",
            "--LEDGER_LEADER_RETRY_INTERVAL=100ms");

    @Test
    void theTrialBalanceReportsZeroOnHealthyBooksAndTheDifferenceOfACorruptedBalance() throws Exception {
        var telemetry = new TestTelemetry();
        var started = Instant.now().getEpochSecond();
        try (var errors = new CapturedErrors();
                var harness = PostingHarness.start(FAST, telemetry.bean())) {
            var shop = UUID.randomUUID();
            var seller = harness.funded(shop, "SELLER_PENDING", 700);

            await(() -> telemetry.gauge(DIFFERENCE).equals(Map.of("SGD", 0L)));
            await(() -> telemetry.gauge(MONTHS_AHEAD).equals(Map.of("", 2L)));
            assertThat(telemetry.gauge(LAST_RUN).get("")).isGreaterThanOrEqualTo(started);
            assertThat(errors.messages).isEmpty();

            corrupt(harness, seller, 5);

            // A seller account has its normal side on the credit side, so more on it makes debits minus credits fall.
            await(() -> telemetry.gauge(DIFFERENCE).equals(Map.of("SGD", -5L)));
            await(() -> !errors.messages.isEmpty());
            assertThat(errors.messages.getFirst())
                    .contains("SGD", "debits 700", "credits 705", "difference -5 minor units");
            // It goes on serving, and repairs nothing.
            harness.entry(payin(shop, seller, 1, PostingHarness.reference()));
            assertThat(harness.balance(seller)).isEqualTo(706);
            assertThat(telemetry.gauge(DIFFERENCE)).isEqualTo(Map.of("SGD", -5L));
        }
    }

    @Test
    void oneOfTwoInstancesRunsTheJobsAndTheOtherTakesOverWhenItStops() throws Exception {
        var first = new TestTelemetry();
        var second = new TestTelemetry();
        try (var harness = PostingHarness.start(FAST, first.bean())) {
            await(() -> first.gauge(DIFFERENCE).containsKey("SGD"));
            await(() -> first.gauge(MONTHS_AHEAD).containsKey(""));
            var other = LedgerUnderTest.serve(harness.database, FAST, second.bean());
            try {
                // Many ticks of the second instance.
                Thread.sleep(1_000);
                assertThat(second.gauge(DIFFERENCE)).isEmpty();
                assertThat(second.gauge(LAST_RUN)).isEmpty();
                assertThat(second.gauge(MONTHS_AHEAD)).isEmpty();

                harness.ledger.close();

                await(() -> second.gauge(DIFFERENCE).equals(Map.of("SGD", 0L)));
                await(() -> second.gauge(MONTHS_AHEAD).equals(Map.of("", 2L)));
                assertThat(second.count("atlas_leader_lock_changes", "trial-balance"))
                        .isEqualTo(1);
            } finally {
                other.close();
            }
        }
    }

    // Acceptance test 12 of the milestone 2 brief. The Go invariant checker is not run here: the harness recomputes the
    // same promises from the rows.
    @Test
    void acceptance12_theTrialBalanceStaysAtZeroDuringThe32ClientRun() throws Exception {
        var telemetry = new TestTelemetry();
        try (var errors = new CapturedErrors();
                var harness = PostingHarness.start(FAST, telemetry.bean());
                var clients = Executors.newFixedThreadPool(32)) {
            var shop = UUID.randomUUID();
            var seller = harness.open(shop, "SELLER_PENDING");
            // The job has run once before the load starts, so the run does not begin with nothing to read.
            await(() -> telemetry.gauge(DIFFERENCE).equals(Map.of("SGD", 0L)));
            var posts = new ArrayList<CompletableFuture<?>>();
            for (int i = 0; i < 640; i++) {
                var entry = payin(shop, seller, 3, PostingHarness.reference());
                posts.add(CompletableFuture.runAsync(() -> postUntilAccepted(harness, entry), clients));
            }
            var all = CompletableFuture.allOf(posts.toArray(CompletableFuture[]::new));
            var seen = new ArrayList<Map<String, Long>>();
            while (!all.isDone()) {
                seen.add(telemetry.gauge(DIFFERENCE));
                Thread.sleep(50);
            }
            get(all);
            var finished = Instant.now().getEpochSecond();
            // A run after the last posting. The instance may have stepped down and taken the lead again, so wait for
            // a value as well.
            await(() -> telemetry.gauge(LAST_RUN).getOrDefault("", 0L) > finished
                    && !telemetry.gauge(DIFFERENCE).isEmpty());

            // A sample may be empty: an instance whose lock session fails its check gives up the lead and stops
            // reporting, which is right on a slow machine. What is reported must be zero, and something must be.
            assertThat(seen)
                    .allSatisfy(values -> assertThat(values.values()).allMatch(difference -> difference == 0L))
                    .anySatisfy(values -> assertThat(values).isNotEmpty());
            assertThat(telemetry.gauge(DIFFERENCE)).isEqualTo(Map.of("SGD", 0L));
            assertThat(errors.messages).isEmpty();
            harness.assertBooksAreRight();
        }
    }

    // 32 clients on one account can wait longer for its row than the lock timeout on a slow machine. Such a call
    // says that nothing was written, and is sent again.
    private static void postUntilAccepted(PostingHarness harness, PostEntryRequest entry) {
        for (int attempt = 1; ; attempt++) {
            try {
                harness.entry(entry);
                return;
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.ABORTED || attempt == 20) {
                    throw e;
                }
            }
        }
    }

    private static void get(CompletableFuture<?> done)
            throws InterruptedException, ExecutionException, TimeoutException {
        done.get(1, TimeUnit.SECONDS);
    }

    /** Only a superuser passes the row-level security to change a balance behind the journal's back. */
    private static void corrupt(PostingHarness harness, String account, long minor) throws SQLException {
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement = connection.prepareStatement(
                        "UPDATE ledger.accounts SET balance_minor = balance_minor + ? WHERE id = ?")) {
            statement.setLong(1, minor);
            statement.setObject(2, UUID.fromString(account));
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("it happened in time").isLessThan(deadline);
            Thread.sleep(50);
        }
    }
}
