package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.BANK;
import static dev.atlas.ledger.integration.PostingHarness.SUSPENSE;
import static dev.atlas.ledger.integration.PostingHarness.assertFails;
import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static dev.atlas.ledger.integration.PostingHarness.failureOf;
import static dev.atlas.ledger.integration.PostingHarness.opening;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static dev.atlas.ledger.integration.PostingHarness.request;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.zaxxer.hikari.HikariDataSource;
import dev.atlas.contracts.ledger.v1.Account;
import dev.atlas.contracts.ledger.v1.Entry;
import dev.atlas.contracts.ledger.v1.ListAccountsRequest;
import dev.atlas.contracts.ledger.v1.ListAccountsResponse;
import dev.atlas.contracts.ledger.v1.ListEntriesRequest;
import dev.atlas.contracts.ledger.v1.TrialBalanceRequest;
import dev.atlas.ledger.application.GetTrialBalance;
import dev.atlas.ledger.application.LedgerStoreUnavailableException;
import dev.atlas.ledger.application.ListAccounts;
import dev.atlas.ledger.application.ListEntries;
import dev.atlas.ledger.application.RecordedEntry;
import dev.atlas.ledger.application.RequestRefusedException;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.MarketplaceId;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** OpenAccount, the reads, and what the database's failures become on the wire. */
class LedgerCallsTest {

    private static PostingHarness harness;

    private final UUID shop = UUID.randomUUID();

    @BeforeAll
    static void start() throws SQLException {
        harness = PostingHarness.start();
        // A posting with one of these references meets a slow statement, or loses its connection, inside the
        // transaction. The function runs as the platform role, which may end its own session.
        try (var connection = harness.connect(LedgerUnderTest.MIGRATOR, LedgerUnderTest.MIGRATOR_PASSWORD);
                var statement = connection.createStatement()) {
            statement.execute("CREATE FUNCTION ledger.test_fault() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                    + " IF NEW.reference = 'slow' THEN PERFORM pg_sleep(8); END IF;"
                    + " IF NEW.reference = 'lost' THEN PERFORM pg_terminate_backend(pg_backend_pid()); END IF;"
                    + " IF NEW.reference = 'readonly' THEN PERFORM set_config('transaction_read_only', 'on', true);"
                    + " END IF;"
                    + " RETURN NEW; END $$");
            // An update that silently changes no row.
            statement.execute("CREATE FUNCTION ledger.test_skip() RETURNS trigger LANGUAGE plpgsql"
                    + " AS $$ BEGIN RETURN NULL; END $$");
            statement.execute("CREATE TRIGGER test_frozen BEFORE UPDATE ON ledger.accounts"
                    + " FOR EACH ROW WHEN (OLD.owner_ref = 'frozen') EXECUTE FUNCTION ledger.test_skip()");
            statement.execute("CREATE TRIGGER test_stuck BEFORE UPDATE ON ledger.bank_movements"
                    + " FOR EACH ROW WHEN (OLD.bank_reference LIKE 'stuck-%') EXECUTE FUNCTION ledger.test_skip()");
            statement.execute("CREATE TRIGGER test_fault BEFORE INSERT ON ledger.journal_entries"
                    + " FOR EACH ROW EXECUTE FUNCTION ledger.test_fault()");
        }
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

    @Test
    void openAccountGivesTheSameAccountForTheSameKeyAndBody() {
        var request = opening("seller:" + UUID.randomUUID() + ":SELLER_PENDING", shop, "SELLER_PENDING");

        var first = harness.stub().openAccount(request);
        var repeat = harness.stub().openAccount(request);

        assertThat(repeat).isEqualTo(first);
        assertThat(UUID.fromString(first.getAccountId()).version()).isEqualTo(7);
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.accounts WHERE idempotency_key = ? AND type = 'SELLER_PENDING'"
                                + " AND marketplace_id = ? AND normal_side = 'CREDIT' AND NOT allow_negative"
                                + " AND balance_minor = 0 AND version = 0 AND owner_ref = 'owner-1'",
                        request.getIdempotencyKey(),
                        shop))
                .isEqualTo(1);
    }

    @Test
    void openAccountRefusesAnotherBodyUnderTheSameKey() {
        var request = opening("account:" + UUID.randomUUID(), shop, "SELLER_PENDING");
        harness.stub().openAccount(request);

        for (var other : List.of(
                request.toBuilder().setType("SELLER_AVAILABLE").build(),
                request.toBuilder().setOwnerRef("someone-else").build(),
                request.toBuilder()
                        .setMarketplaceId(UUID.randomUUID().toString())
                        .build())) {
            assertFails(() -> harness.stub().openAccount(other), Status.Code.ALREADY_EXISTS, "IDEMPOTENCY_CONFLICT");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "BANK_SAFEGUARDING, true, SGD, k",
        "BANK_SAFEGUARDING, false, SGD, k",
        "SUSPENSE, false, SGD, k",
        "REFUNDS_IN_TRANSIT, false, SGD, k",
        "SELLER_PENDING, false, SGD, k",
        "NO_SUCH_TYPE, true, SGD, k",
        "SELLER_PENDING, true, IDR, k",
        "SELLER_PENDING, true, XXXX, k",
        "SELLER_PENDING, true, SGD, ''"
    })
    void openAccountRefusesWhatIsNotAnAccount(String type, boolean ofShop, String currency, String key) {
        var request =
                opening(key.isEmpty() ? "" : "account:" + UUID.randomUUID(), ofShop ? shop : null, type).toBuilder()
                        .setCurrency(currency)
                        .build();

        assertFails(() -> harness.stub().openAccount(request), Status.Code.INVALID_ARGUMENT, "VALIDATION_FAILED");
    }

    @Test
    void concurrentOpensWithOneKeyMakeOneAccount() throws Exception {
        var request = opening("account:" + UUID.randomUUID(), shop, "MARKETPLACE_FEES");
        var ids = new ArrayList<String>();

        try (var executor = Executors.newFixedThreadPool(8)) {
            var calls = new ArrayList<Future<String>>();
            for (int i = 0; i < 16; i++) {
                calls.add(executor.submit(
                        () -> harness.stub().openAccount(request).getAccountId()));
            }
            for (var call : calls) {
                ids.add(call.get());
            }
        }

        assertThat(ids).hasSize(16).containsOnly(ids.get(0));
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.accounts WHERE idempotency_key = ?", request.getIdempotencyKey()))
                .isEqualTo(1);
    }

    // Milestone 3a-1, slice 1.
    @Test
    void m3a1Slice1ListAccountsPagesByIdAndFiltersByOwnerAndType() {
        var seller = UUID.randomUUID().toString();
        var pending = openFor(shop, seller, "SELLER_PENDING");
        var available = openFor(shop, seller, "SELLER_AVAILABLE");
        var other = openFor(shop, UUID.randomUUID().toString(), "SELLER_PENDING");
        harness.entry(payin(shop, pending, 500, reference()));

        var wallet = listAccounts(ListAccountsRequest.newBuilder().setOwnerRef(seller));

        assertThat(wallet.getNextCursor()).isEmpty();
        assertThat(wallet.getAccountsList())
                .extracting(
                        Account::getId,
                        Account::getMarketplaceId,
                        Account::getType,
                        Account::getOwnerRef,
                        a -> a.getBalance().getAmountMinor(),
                        a -> a.getBalance().getCurrency())
                .containsExactlyInAnyOrder(
                        tuple(pending, shop.toString(), "SELLER_PENDING", seller, 500L, "SGD"),
                        tuple(available, shop.toString(), "SELLER_AVAILABLE", seller, 0L, "SGD"));
        assertThat(listAccounts(ListAccountsRequest.newBuilder()
                                .setOwnerRef(seller)
                                .setType("SELLER_AVAILABLE"))
                        .getAccountsList())
                .extracting(Account::getId)
                .containsExactly(available);

        var ids = new ArrayList<String>();
        var sizes = new ArrayList<Integer>();
        var cursor = "";
        do {
            var page = listAccounts(ListAccountsRequest.newBuilder()
                    .setOwnerRef(seller)
                    .setLimit(1)
                    .setCursor(cursor));
            sizes.add(page.getAccountsCount());
            page.getAccountsList().forEach(a -> ids.add(a.getId()));
            cursor = page.getNextCursor();
        } while (!cursor.isEmpty());
        assertThat(sizes).containsExactly(1, 1);
        assertThat(ids).containsExactlyInAnyOrder(pending, available).isSorted();

        // The platform's own accounts are listed to platform scope, with no marketplace.
        var bank = listAccounts(ListAccountsRequest.newBuilder().setType("BANK_SAFEGUARDING"));
        assertThat(bank.getAccountsList())
                .extracting(Account::getId, Account::getMarketplaceId, Account::getOwnerRef)
                .containsExactly(tuple(BANK, "", ""));
        assertThat(listAccounts(ListAccountsRequest.newBuilder().setLimit(1000)).getAccountsList())
                .extracting(Account::getId)
                .contains(BANK, SUSPENSE, pending, available, other)
                .isSorted();
    }

    @Test
    void m3a1Slice1ListAccountsOfAnotherMarketplaceIsEmpty() {
        var seller = UUID.randomUUID().toString();
        openFor(UUID.randomUUID(), seller, "SELLER_PENDING");
        var caller = Caller.marketplace("edge-api", new MarketplaceId(shop));

        var page = harness.ledger
                .getBean(ListAccounts.class)
                .list(caller, Optional.of(seller), Optional.empty(), 0, Optional.empty());

        assertThat(page.accounts()).isEmpty();
        assertThat(page.nextCursor()).isEmpty();
    }

    // A release moves money between the two accounts of a wallet. A read that took them at two moments would see the
    // sum change.
    @Test
    void m3a1Slice1ListAccountsReadsAWalletFromOneSnapshot() throws Exception {
        var seller = UUID.randomUUID().toString();
        var pending = openFor(shop, seller, "SELLER_PENDING");
        var available = openFor(shop, seller, "SELLER_AVAILABLE");
        harness.entry(payin(shop, pending, 100, reference()));
        var wallet = ListAccountsRequest.newBuilder().setOwnerRef(seller);

        try (var pool = Executors.newSingleThreadExecutor()) {
            var releases = pool.submit(() -> {
                for (int i = 0; i < 100; i++) {
                    harness.entry(request("release", shop, debit(pending, 1), credit(available, 1))
                            .build());
                }
            });
            do {
                assertThat(listAccounts(wallet).getAccountsList().stream()
                                .mapToLong(a -> a.getBalance().getAmountMinor())
                                .sum())
                        .isEqualTo(100);
            } while (!releases.isDone());
            releases.get(60, TimeUnit.SECONDS);
        }
        assertThat(harness.balance(available)).isEqualTo(100);
    }

    @Test
    void m3a1Slice1ListAccountsRefusesAMalformedQuery() {
        for (var query : List.of(
                ListAccountsRequest.newBuilder().setLimit(-1).build(),
                ListAccountsRequest.newBuilder().setCursor("abc").build(),
                ListAccountsRequest.newBuilder().setType("NO_SUCH_TYPE").build(),
                ListAccountsRequest.newBuilder().setOwnerRef("a\0b").build())) {
            assertFails(() -> harness.stub().listAccounts(query), Status.Code.INVALID_ARGUMENT, "VALIDATION_FAILED");
        }
    }

    private String openFor(UUID marketplace, String owner, String type) {
        return harness.stub()
                .openAccount(opening("account:" + UUID.randomUUID(), marketplace, type).toBuilder()
                        .setOwnerRef(owner)
                        .build())
                .getAccountId();
    }

    private ListAccountsResponse listAccounts(ListAccountsRequest.Builder request) {
        return harness.stub().listAccounts(request.build());
    }

    @Test
    void listEntriesPagesByIdAndFiltersByAccount() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var other = harness.open(shop, "SELLER_PENDING");
        var posted = new ArrayList<Entry>();
        for (int i = 0; i < 5; i++) {
            posted.add(harness.entry(payin(shop, seller, 1, reference())));
            harness.entry(payin(shop, other, 1, reference()));
        }

        var pages = new ArrayList<Entry>();
        var cursor = "";
        var sizes = new ArrayList<Integer>();
        do {
            var page = harness.stub()
                    .listEntries(ListEntriesRequest.newBuilder()
                            .setAccountId(seller)
                            .setLimit(2)
                            .setCursor(cursor)
                            .build());
            sizes.add(page.getEntriesCount());
            pages.addAll(page.getEntriesList());
            cursor = page.getNextCursor();
        } while (!cursor.isEmpty());

        assertThat(sizes).containsExactly(2, 2, 1);
        assertThat(pages)
                .containsExactlyInAnyOrderElementsOf(posted)
                .extracting(Entry::getId)
                .isSorted();

        var all = harness.stub().listEntries(ListEntriesRequest.getDefaultInstance());
        assertThat(all.getEntriesList())
                .containsAll(posted)
                .extracting(Entry::getId)
                .isSorted();
        var none = harness.stub()
                .listEntries(ListEntriesRequest.newBuilder()
                        .setAccountId(UUID.randomUUID().toString())
                        .build());
        assertThat(none.getEntriesList()).isEmpty();
        assertThat(none.getNextCursor()).isEmpty();
    }

    @Test
    void listEntriesRefusesAMalformedQuery() {
        for (var query : List.of(
                ListEntriesRequest.newBuilder().setLimit(-1).build(),
                ListEntriesRequest.newBuilder().setCursor("abc").build(),
                ListEntriesRequest.newBuilder().setAccountId("abc").build())) {
            assertFails(() -> harness.stub().listEntries(query), Status.Code.INVALID_ARGUMENT, "VALIDATION_FAILED");
        }
    }

    // The use case itself. The same rule over gRPC, with a tenant token, is in TokenAcceptanceTest.
    @Test
    void aCallerOfOneMarketplaceSeesItsOwnEntriesOnlyAndNoTrialBalance() {
        var theirShop = UUID.randomUUID();
        var mine = harness.open(shop, "SELLER_PENDING");
        var theirs = harness.open(theirShop, "SELLER_PENDING");
        var myEntry = harness.entry(payin(shop, mine, 1, reference()));
        harness.entry(payin(theirShop, theirs, 1, reference()));
        var caller = Caller.marketplace("edge-api", new MarketplaceId(shop));
        var list = harness.ledger.getBean(ListEntries.class);

        var all = list.list(caller, Optional.empty(), 0, Optional.empty());
        var onTheBank = list.list(caller, Optional.of(AccountId.parse(BANK)), 0, Optional.empty());
        var onTheirs = list.list(caller, Optional.of(AccountId.parse(theirs)), 0, Optional.empty());

        assertThat(all.entries()).extracting(e -> e.id().toString()).containsExactly(myEntry.getId());
        assertThat(onTheBank.entries())
                .extracting(RecordedEntry::marketplaceId)
                .containsExactly(Optional.of(new MarketplaceId(shop)));
        assertThat(onTheirs.entries()).isEmpty();
        var trial = harness.ledger.getBean(GetTrialBalance.class);
        assertThatThrownBy(() -> trial.trialBalance(caller))
                .isInstanceOfSatisfying(
                        RequestRefusedException.class,
                        e -> assertThat(e.reason()).isEqualTo(RequestRefusedException.Reason.FORBIDDEN));
    }

    @Test
    void theTrialBalanceAddsUpEachSideAndDiffersByNothing() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var before = harness.stub().trialBalance(TrialBalanceRequest.getDefaultInstance());

        harness.entry(payin(shop, seller, 700, reference()));

        var after = harness.stub().trialBalance(TrialBalanceRequest.getDefaultInstance());
        assertThat(after.getTotalDebits().getAmountMinor())
                .isEqualTo(before.getTotalDebits().getAmountMinor() + 700);
        assertThat(after.getTotalCredits()).isEqualTo(after.getTotalDebits());
        assertThat(after.getDifference().getAmountMinor()).isZero();
        assertThat(after.getDifference().getCurrency()).isEqualTo("SGD");
    }

    @Test
    void aLockWaitThatTimesOutIsAbortedAndCanBeSentAgain() throws SQLException {
        var seller = harness.open(shop, "SELLER_PENDING");
        var onSuspense = PostingHarness.request("suspense-assign", shop, debit(SUSPENSE, 1), credit(seller, 1))
                .build();
        var before = harness.written();

        try (var connection = harness.connect(LedgerUnderTest.PLATFORM, LedgerUnderTest.PLATFORM_PASSWORD);
                var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT * FROM ledger.accounts WHERE id = '" + SUSPENSE + "' FOR UPDATE");

            assertFails(() -> harness.post(onSuspense), Status.Code.ABORTED, "RESOURCE_BUSY");

            connection.rollback();
        }
        assertThat(harness.written()).isEqualTo(before);
        harness.entry(onSuspense);
    }

    // The lock on the key keeps two postings apart, so the unique key is reached here by a write that does not take it:
    // an answer is stored after the posting has looked for one and while it waits for an account.
    @Test
    void aPostingThatFindsItsKeyTakenAtTheEndAnswersFromTheStoredAnswer() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        var request = payin(shop, seller, 1, reference());
        var entries = harness.count("SELECT count(*) FROM ledger.journal_entries");
        CompletableFuture<StatusRuntimeException> call;

        try (var connection = harness.connect(LedgerUnderTest.PLATFORM, LedgerUnderTest.PLATFORM_PASSWORD);
                var lock = connection.createStatement();
                var answer = connection.prepareStatement("INSERT INTO ledger.entry_answers"
                        + " (idempotency_key, request_hash, refusal) VALUES (?, ?, 'INSUFFICIENT_FUNDS')")) {
            connection.setAutoCommit(false);
            lock.execute("SELECT * FROM ledger.accounts WHERE id = '" + seller + "' FOR UPDATE");
            call = CompletableFuture.supplyAsync(() -> failureOf(() -> harness.post(request)));
            harness.awaitALockWait();
            answer.setString(1, request.getIdempotencyKey());
            // The hash of no request, so that the second look finds an answer for another body.
            answer.setBytes(2, new byte[32]);
            answer.executeUpdate();
            connection.commit();
        }

        var failure = call.get(30, TimeUnit.SECONDS);
        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.ALREADY_EXISTS);
        assertThat(PostingHarness.reasonOf(failure)).isEqualTo("IDEMPOTENCY_CONFLICT");
        assertThat(harness.count("SELECT count(*) FROM ledger.journal_entries")).isEqualTo(entries);
        assertThat(harness.balance(seller)).isZero();
    }

    @Test
    void aStatementTimeoutIsAbortedAndWritesNothing() {
        var slow = payin(shop, harness.open(shop, "SELLER_PENDING"), 1, reference()).toBuilder()
                .setReference("slow")
                .build();
        var before = harness.written();

        assertFails(() -> harness.post(slow), Status.Code.ABORTED, "RESOURCE_BUSY");

        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void aReadOnlyTransactionIsUnavailableAndItsConnectionIsDropped() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        var readOnly = payin(shop, seller, 1, reference()).toBuilder()
                .setReference("readonly")
                .build();
        var before = harness.written();
        var sessions = platformSessions();

        var failure = failureOf(() -> harness.post(readOnly));

        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(harness.written()).isEqualTo(before);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (platformSessions().containsAll(sessions)) {
            assertThat(System.nanoTime()).as("a session was closed in time").isLessThan(deadline);
            Thread.sleep(100);
        }
        harness.entry(payin(shop, seller, 1, reference()));
    }

    @Test
    void anUpdateOfABalanceThatChangesNoRowRollsEverythingBack() {
        var frozen = harness.stub()
                .openAccount(opening("account:" + UUID.randomUUID(), shop, "SELLER_PENDING").toBuilder()
                        .setOwnerRef("frozen")
                        .build())
                .getAccountId();
        var request = payin(shop, frozen, 1, reference());
        var before = harness.written();

        assertThat(failureOf(() -> harness.post(request)).getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void anUpdateOfABankNetThatChangesNoRowRollsEverythingBack() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var request = payin(shop, seller, 1, "stuck-" + reference());
        var before = harness.written();

        assertThat(failureOf(() -> harness.post(request)).getStatus().getCode()).isEqualTo(Status.Code.INTERNAL);
        assertThat(harness.written()).isEqualTo(before);
    }

    // The server ends the session after the role's 10 seconds of idleness.
    @Test
    void aSessionLeftIdleInItsTransactionIsUnavailable() {
        var units = harness.ledger.getBean(PlatformUnitOfWork.class);

        assertThatThrownBy(() -> units.execute(session -> {
                    session.now();
                    sleep(11_000);
                    return session.now();
                }))
                .isInstanceOf(LedgerStoreUnavailableException.class);
    }

    // The database's default is changed, so that it is the pool that sets the level.
    @Test
    void theServiceUsesReadCommittedWhateverTheDatabaseDefaultsTo() throws SQLException {
        var pool = harness.ledger.getBean("platformDataSource", HikariDataSource.class);
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement = connection.createStatement()) {
            statement.execute("ALTER ROLE ledger_platform SET default_transaction_isolation = 'serializable'");
            try {
                // Every connection is made again, under the new default.
                pool.getHikariPoolMXBean().softEvictConnections();
                try (var pooled = pool.getConnection()) {
                    assertThat(pooled.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_READ_COMMITTED);
                }
            } finally {
                statement.execute("ALTER ROLE ledger_platform RESET default_transaction_isolation");
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static Set<Long> platformSessions() throws SQLException {
        var sessions = new HashSet<Long>();
        try (var connection = harness.connect(harness.database.getUsername(), harness.database.getPassword());
                var statement = connection.createStatement();
                var rows =
                        statement.executeQuery("SELECT pid FROM pg_stat_activity WHERE usename = 'ledger_platform'")) {
            while (rows.next()) {
                sessions.add(rows.getLong(1));
            }
        }
        return sessions;
    }

    @Test
    void aLostConnectionIsUnavailableAndTheLedgerGoesOn() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var lost = payin(shop, seller, 1, reference()).toBuilder()
                .setReference("lost")
                .build();
        var before = harness.written();

        var failure = failureOf(() -> harness.post(lost));

        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(harness.written()).isEqualTo(before);
        harness.entry(payin(shop, seller, 1, reference()));
    }
}
