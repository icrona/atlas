package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.BANK;
import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static dev.atlas.ledger.integration.PostingHarness.failureOf;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reasonOf;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static dev.atlas.ledger.integration.PostingHarness.request;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.Entry;
import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.contracts.ledger.v1.PostEntryResponse;
import dev.atlas.contracts.ledger.v1.Posting;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * What a posting holds while it waits, and what it does once it has waited. A second connection holds the lock that the
 * posting meets. The service gives up a lock wait after 2 seconds, so each test lets go well within that.
 */
class PostingLockTest {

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
    }

    // Making a month locks accounts, then the journal (V5). A posting that held a journal table while it waited for
    // accounts would deadlock with it.
    @Test
    void thePostingHoldsNoJournalTableWhileItWaitsForAccounts() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        CompletableFuture<PostEntryResponse> call;

        try (var blocker = superuser();
                var statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.execute("LOCK TABLE ledger.accounts IN SHARE ROW EXCLUSIVE MODE");
            call = post(payin(shop, seller, 1, reference()));
            awaitLockWaits(1);

            assertThat(
                            number(
                                    statement,
                                    "SELECT count(*) FROM pg_locks l JOIN pg_class c ON c.oid = l.relation"
                                            + " WHERE NOT l.granted AND c.relname = 'accounts' AND l.mode = 'RowExclusiveLock'"))
                    .as("the posting waits to write accounts")
                    .isEqualTo(1);
            assertThat(number(
                            statement,
                            "SELECT count(*) FROM pg_locks held JOIN pg_class c ON c.oid = held.relation"
                                    + " WHERE held.granted AND held.mode = 'RowExclusiveLock'"
                                    + " AND (c.relname LIKE 'journal\\_entries%' OR c.relname LIKE 'postings%')"
                                    + " AND held.pid IN (SELECT pid FROM pg_locks WHERE NOT granted)"))
                    .as("locks on the journal held by the waiting posting")
                    .isZero();
            blocker.rollback();
        }
        assertThat(call.get(30, TimeUnit.SECONDS).hasEntry()).isTrue();
    }

    // The row is locked and left as it is. Had the holder changed it, PostgreSQL would evaluate the locking query's
    // select list again after the wait, which would hide a clock read too early.
    @Test
    void theClockIsReadAfterTheLastAccountLockIsGranted() throws Exception {
        // The platform's bank account has the lowest id, so the seller's row is the last one the posting locks.
        var seller = harness.open(shop, "SELLER_PENDING");
        CompletableFuture<PostEntryResponse> call;
        Instant released;

        try (var blocker = superuser();
                var statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.execute("SELECT * FROM ledger.accounts WHERE id = '" + seller + "' FOR UPDATE");
            call = post(payin(shop, seller, 1, reference()));
            awaitLockWaits(1);
            Thread.sleep(300);
            try (var result = statement.executeQuery("SELECT pg_catalog.clock_timestamp()")) {
                assertThat(result.next()).isTrue();
                released = result.getObject(1, OffsetDateTime.class).toInstant();
            }
            blocker.rollback();
        }

        var created = call.get(30, TimeUnit.SECONDS).getEntry().getCreatedAt();
        assertThat(Instant.ofEpochSecond(created.getSeconds(), created.getNanos()))
                .isAfter(released);
    }

    @Test
    void aSecondRecordingWaitsAndIsRefusedWhenTheFirstCommits() throws Exception {
        var bankReference = reference();
        var seller = harness.open(shop, "SELLER_PENDING");
        CompletableFuture<PostEntryResponse> first;
        CompletableFuture<StatusRuntimeException> second;

        try (var blocker = superuser();
                var statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            // The first posting stops at its write, with its accounts and its bank reference locked.
            statement.execute("LOCK TABLE ledger.accounts IN SHARE ROW EXCLUSIVE MODE");
            first = post(payin(shop, seller, 1, bankReference));
            awaitLockWaits(1);
            second = refusal(payin(shop, seller, 1, bankReference));
            awaitLockWaits(2);
            assertThat(second).isNotDone();
            blocker.rollback();
        }

        assertThat(first.get(30, TimeUnit.SECONDS).hasEntry()).isTrue();
        var failure = second.get(30, TimeUnit.SECONDS);
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.FAILED_PRECONDITION);
        assertThat(reasonOf(failure)).isEqualTo("BANK_REFERENCE_ALREADY_RECORDED");
    }

    @Test
    void aSecondRecordingWaitsAndIsPostedWhenTheFirstRollsBack() throws Exception {
        var bankReference = reference();
        var seller = harness.open(shop, "SELLER_PENDING");
        CompletableFuture<StatusRuntimeException> first;
        CompletableFuture<PostEntryResponse> second;

        try (var blocker = superuser();
                var statement = blocker.createStatement()) {
            blocker.setAutoCommit(false);
            statement.execute("LOCK TABLE ledger.accounts IN SHARE ROW EXCLUSIVE MODE");
            first = refusal(payin(shop, seller, 1, bankReference));
            awaitLockWaits(1);
            second = post(payin(shop, seller, 1, bankReference));
            awaitLockWaits(2);
            // Ends the first posting's statement, so its transaction rolls back.
            statement.execute("SELECT pg_cancel_backend(pid) FROM pg_locks l JOIN pg_class c ON c.oid = l.relation"
                    + " WHERE NOT l.granted AND c.relname = 'accounts'");
            var failure = first.get(30, TimeUnit.SECONDS);
            assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.ABORTED);
            blocker.rollback();
        }

        assertThat(second.get(30, TimeUnit.SECONDS).hasEntry()).isTrue();
        assertThat(harness.balance(seller)).isEqualTo(1);
    }

    // The most postings an entry may have, each on its own account, so the most rows that one statement writes. The
    // service cuts a statement off after 5 seconds and answers ABORTED, so an entry that does not fit is never posted.
    // No time is measured here: a busy machine would fail it. A call that is cut off now and then is sent again.
    @Test
    void anEntryWithTheMostPostingsIsPostedInsideTheStatementTimeout() {
        var postings = new ArrayList<Posting>();
        postings.add(debit(BANK, 99));
        for (int i = 0; i < 99; i++) {
            postings.add(credit(harness.open(shop, "SELLER_PENDING"), 1));
        }
        var bankReference = reference();
        var entry = request("payin", shop, postings.toArray(Posting[]::new))
                .setBankReference(bankReference)
                .build();

        Entry posted = entryRetryingAborted(entry);

        assertThat(posted.getPostingsList()).isEqualTo(postings);
    }

    // ABORTED says that nothing was written, so the same key is sent again.
    private static Entry entryRetryingAborted(PostEntryRequest request) {
        for (int attempt = 1; ; attempt++) {
            try {
                return harness.entry(request);
            } catch (StatusRuntimeException e) {
                if (e.getStatus().getCode() != Status.Code.ABORTED || attempt == 5) {
                    throw e;
                }
            }
        }
    }

    private CompletableFuture<PostEntryResponse> post(PostEntryRequest request) {
        return CompletableFuture.supplyAsync(() -> harness.post(request));
    }

    /** A call that is expected to fail. */
    private CompletableFuture<StatusRuntimeException> refusal(PostEntryRequest request) {
        return CompletableFuture.supplyAsync(() -> failureOf(() -> harness.post(request)));
    }

    private static Connection superuser() throws SQLException {
        return harness.connect(harness.database.getUsername(), harness.database.getPassword());
    }

    private static long number(Statement statement, String query) throws SQLException {
        try (var result = statement.executeQuery(query)) {
            assertThat(result.next()).isTrue();
            return result.getLong(1);
        }
    }

    /** Returns once this many calls of the service wait for a lock in the database. */
    private static void awaitLockWaits(int calls) throws SQLException, InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try (var connection = superuser();
                var statement = connection.createStatement()) {
            while (number(
                            statement,
                            "SELECT count(*) FROM pg_stat_activity"
                                    + " WHERE usename = 'ledger_platform' AND wait_event_type = 'Lock'")
                    < calls) {
                assertThat(System.nanoTime()).as("a call waited for a lock").isLessThan(deadline);
                Thread.sleep(10);
            }
        }
    }
}
