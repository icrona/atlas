package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.BANK;
import static dev.atlas.ledger.integration.PostingHarness.SUSPENSE;
import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static dev.atlas.ledger.integration.PostingHarness.failureOf;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reasonOf;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static dev.atlas.ledger.integration.PostingHarness.request;
import static dev.atlas.ledger.integration.PostingHarness.reversal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ReversedOnceTest {

    private static PostingHarness harness;

    private final UUID shop = UUID.randomUUID();

    @BeforeAll
    static void start() {
        harness = PostingHarness.start();
    }

    @AfterAll
    static void stop() {
        if (harness != null) {
            harness.close();
        }
    }

    @AfterEach
    void theBooksStayRight() {
        harness.assertBooksAreRight();
        assertThat(harness.count("SELECT count(*) FROM (SELECT reverses_entry_id FROM ledger.journal_entries"
                        + " WHERE reverses_entry_id IS NOT NULL GROUP BY reverses_entry_id HAVING count(*) > 1) t"))
                .as("entries reversed twice")
                .isZero();
    }

    @Test
    void aSecondReversalOfAnEntryIsRefusedAfterARestoreAndWritesNothing() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var reference = reference();
        var payIn = harness.entry(payin(shop, seller, 100, reference));
        var first = reversal(shop, seller, 100, reference, payIn.getId(), 100);
        var reversed = harness.entry(first);
        harness.entry(restore(reference, 100));
        // The seller has money again, so nothing but the rule stands in the way.
        harness.entry(payin(shop, seller, 100, reference()));
        var before = harness.written();
        long bank = harness.balance(BANK);

        var failure = failureOf(() -> harness.post(reversal(shop, seller, 100, reference, payIn.getId(), 100)));

        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
        assertThat(reasonOf(failure)).isEqualTo("VALIDATION_FAILED");
        assertThat(harness.written()).isEqualTo(before);
        assertThat(harness.balance(seller)).isEqualTo(100);
        assertThat(harness.balance(BANK)).isEqualTo(bank);
        assertThat(net(reference)).isEqualTo(100);
        // The key of the first reversal still has its answer.
        assertThat(harness.entry(first)).isEqualTo(reversed);
    }

    // The restore's recording has not been reversed, so the rule does not speak of it. The design's key for a pay-in
    // reversal is used up by then, which is for payments to keep to.
    @Test
    void theRecordingOfARestoreCanBeReversed() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var reference = reference();
        var payIn = harness.entry(payin(shop, seller, 100, reference));
        harness.entry(reversal(shop, seller, 100, reference, payIn.getId(), 100));
        var restored = harness.entry(restore(reference, 100));

        harness.entry(request("payin-reverse", null, debit(SUSPENSE, 100), credit(BANK, 100))
                .setBankReference(reference)
                .setReversesEntryId(restored.getId())
                .setExpectedNetMinor(100)
                .build());

        assertThat(net(reference)).isZero();
    }

    @Test
    void ofTwoReversalsOfOneEntryAtOnceExactlyOneSucceeds() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        for (int round = 0; round < 20; round++) {
            var reference = reference();
            var payIn = harness.entry(payin(shop, seller, 10, reference));
            var start = new CyclicBarrier(2);
            var one = reversalAfter(start, reversal(shop, seller, 10, reference, payIn.getId(), 10));
            var two = reversalAfter(start, reversal(shop, seller, 10, reference, payIn.getId(), 10));

            assertThat(List.of(one.get(60, TimeUnit.SECONDS), two.get(60, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("POSTED", "NET_CHANGED");
            assertThat(net(reference)).isZero();
        }
        assertThat(harness.balance(seller)).isZero();
    }

    // The case that the net rule lets through: the second reversal starts before the first has committed, and reaches
    // the net after a restore. The calls queue on the bank account's row, in this order, while the test holds it.
    // PostgreSQL does not promise to serve them in that order. A second reversal that gets in before the restore is
    // told that the net changed, so such a round proves nothing, and more rounds are run.
    @Test
    void aReversalThatWaitedBehindTheFirstOneAndARestoreIsRefused() throws Exception {
        var seller = harness.funded(shop, "SELLER_PENDING", 1000);
        int behindTheRestore = 0;
        for (int round = 0; round < 20 && behindTheRestore < 3; round++) {
            var reference = reference();
            var payIn = harness.entry(payin(shop, seller, 10, reference));
            CompletableFuture<String> first;
            CompletableFuture<String> restore;
            CompletableFuture<String> second;

            try (var blocker = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                    var statement = blocker.createStatement()) {
                blocker.setAutoCommit(false);
                statement.execute("SELECT * FROM ledger.accounts WHERE id = '" + BANK + "' FOR UPDATE");
                first = answerTo(reversal(shop, seller, 10, reference, payIn.getId(), 10));
                awaitLockWaits(1);
                restore = answerTo(restore(reference, 10));
                awaitLockWaits(2);
                second = answerTo(reversal(shop, seller, 10, reference, payIn.getId(), 10));
                awaitLockWaits(3);
                blocker.rollback();
            }

            assertThat(first.get(60, TimeUnit.SECONDS)).isEqualTo("POSTED");
            assertThat(restore.get(60, TimeUnit.SECONDS)).isEqualTo("POSTED");
            var answer = second.get(60, TimeUnit.SECONDS);
            assertThat(answer).isIn("VALIDATION_FAILED", "NET_CHANGED");
            assertThat(net(reference)).isEqualTo(10);
            if (answer.equals("VALIDATION_FAILED")) {
                behindTheRestore++;
            }
        }
        assertThat(behindTheRestore).isEqualTo(3);
    }

    // A second defence, should the lock or the check ever be lost.
    @Test
    void theDatabaseTakesAReversedEntryOnce() throws SQLException {
        var id = UUID.randomUUID();
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement = connection.createStatement()) {
            var insert = "INSERT INTO ledger.reversed_entries (entry_id) VALUES ('" + id + "')";
            statement.execute(insert);

            assertThatThrownBy(() -> statement.execute(insert)).hasMessageContaining("reversed_entries_pkey");
            statement.execute("DELETE FROM ledger.reversed_entries WHERE entry_id = '" + id + "'");
        }
    }

    private static PostEntryRequest restore(String bankReference, long minor) {
        return request("credit-restore", null, debit(BANK, minor), credit(SUSPENSE, minor))
                .setBankReference(bankReference)
                .build();
    }

    private long net(String bankReference) {
        return harness.count("SELECT net_minor FROM ledger.bank_movements WHERE bank_reference = ?", bankReference);
    }

    /** {@code POSTED}, or the detail code of the refusal. */
    private static CompletableFuture<String> answerTo(PostEntryRequest request) {
        return CompletableFuture.supplyAsync(() -> answer(request));
    }

    private static CompletableFuture<String> reversalAfter(CyclicBarrier start, PostEntryRequest request) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                start.await(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return answer(request);
        });
    }

    // ABORTED says that nothing was written, so a call that a busy machine cut off is sent again.
    private static String answer(PostEntryRequest request) {
        for (int attempt = 1; ; attempt++) {
            try {
                assertThat(harness.post(request).hasEntry()).isTrue();
                return "POSTED";
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.ABORTED || attempt == 5) {
                    return reasonOf(e);
                }
            }
        }
    }

    private static void awaitLockWaits(int calls) throws SQLException, InterruptedException {
        var deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement = connection.createStatement()) {
            while (true) {
                try (var result = statement.executeQuery("SELECT count(*) FROM pg_stat_activity"
                        + " WHERE usename = 'ledger_platform' AND wait_event_type = 'Lock'")) {
                    assertThat(result.next()).isTrue();
                    if (result.getLong(1) >= calls) {
                        return;
                    }
                }
                assertThat(System.nanoTime()).as("a call waited for a lock").isLessThan(deadline);
                Thread.sleep(10);
            }
        }
    }
}
