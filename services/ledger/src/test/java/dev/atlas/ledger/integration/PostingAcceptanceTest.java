package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.BANK;
import static dev.atlas.ledger.integration.PostingHarness.SUSPENSE;
import static dev.atlas.ledger.integration.PostingHarness.TRACEPARENT;
import static dev.atlas.ledger.integration.PostingHarness.assertFails;
import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static dev.atlas.ledger.integration.PostingHarness.failureOf;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static dev.atlas.ledger.integration.PostingHarness.request;
import static dev.atlas.ledger.integration.PostingHarness.reversal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.atlas.contracts.ledger.events.v1.EntryPosted;
import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.contracts.ledger.v1.RefusalReason;
import io.grpc.Status;
import java.sql.SQLException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The acceptance tests of the milestone 2 brief that posting answers for, by their numbers. */
class PostingAcceptanceTest {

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
        harness.clock.reset();
        harness.assertBooksAreRight();
    }

    @Test
    void acceptance01_aBalancedEntryMovesTheBalancesAndIsReturned() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var bankBefore = harness.balance(BANK);
        var reference = reference();

        var entry = harness.entry(payin(shop, seller, 10_000, reference));

        assertThat(UUID.fromString(entry.getId()).version()).isEqualTo(7);
        assertThat(entry.getMarketplaceId()).isEqualTo(shop.toString());
        assertThat(entry.getKind()).isEqualTo("payin");
        assertThat(entry.getBankReference()).isEqualTo(reference);
        assertThat(entry.getEffectiveAt()).isEqualTo(entry.getCreatedAt());
        assertThat(entry.getPostingsList()).containsExactly(debit(BANK, 10_000), credit(seller, 10_000));
        assertThat(harness.balance(seller)).isEqualTo(10_000);
        assertThat(harness.balance(BANK)).isEqualTo(bankBefore + 10_000);
        assertThat(harness.count("SELECT net_minor FROM ledger.bank_movements WHERE bank_reference = ?", reference))
                .isEqualTo(10_000);
    }

    @Test
    void acceptance02_aRepeatReturnsTheSameEntryAndWritesConfirmedAt() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var fees = harness.open(shop, "MARKETPLACE_FEES");
        var available = harness.open(shop, "SELLER_AVAILABLE");
        harness.entry(payin(shop, seller, 500, reference()));
        // Postings in an order that is not the lock order, and a time finer than the database keeps.
        var release = request("release", shop, credit(fees, 3), debit(seller, 100), credit(available, 97))
                .setReference("order-1")
                .setActor("someone")
                .setReason("done")
                .setEffectiveAt(com.google.protobuf.Timestamp.newBuilder()
                        .setSeconds(1_700_000_000)
                        .setNanos(123_456_789))
                .build();
        var first = harness.entry(release);
        var confirmed =
                "SELECT count(*) FROM ledger.entry_answers WHERE idempotency_key = ?" + " AND confirmed_at IS NOT NULL";
        assertThat(harness.count(confirmed, release.getIdempotencyKey())).isZero();

        var repeat = harness.entry(release);

        assertThat(repeat).isEqualTo(first);
        assertThat(first.getEffectiveAt().getNanos()).isEqualTo(123_456_000);
        assertThat(harness.count(confirmed, release.getIdempotencyKey())).isEqualTo(1);
        assertThat(harness.balance(seller)).isEqualTo(400);
    }

    @Test
    void acceptance03_theSameKeyWithAnotherBodyIsAConflict() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var original = payin(shop, seller, 100, reference());
        harness.entry(original);
        var before = harness.written();
        var other = original.toBuilder().setReference("another").build();

        assertFails(() -> harness.post(other), Status.Code.ALREADY_EXISTS, "IDEMPOTENCY_CONFLICT");
        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void acceptance04_anOverdraftIsRefusedAndStaysRefusedAfterMoneyArrives() {
        var available = harness.funded(shop, "SELLER_AVAILABLE", 100);
        var transit = harness.open(shop, "PAYOUTS_IN_TRANSIT");
        var payout = request("payout-reserve", shop, debit(available, 150), credit(transit, 150))
                .build();
        var before = harness.written();

        var refused = harness.post(payout);

        assertThat(refused.getRefusal().getReason()).isEqualTo(RefusalReason.REFUSAL_REASON_INSUFFICIENT_FUNDS);
        var after = harness.written();
        // One more answer, and nothing else.
        assertThat(after.get(2)).isEqualTo(before.get(2) + 1);
        assertThat(after).element(0).isEqualTo(before.get(0));
        assertThat(after).element(5).isEqualTo(before.get(5));
        assertThat(harness.balance(available)).isEqualTo(100);

        harness.entry(payin(shop, available, 1_000, reference()));

        assertThat(harness.post(payout)).isEqualTo(refused);
        assertThat(harness.balance(available)).isEqualTo(1_100);
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.entry_answers WHERE idempotency_key = ?"
                                + " AND confirmed_at IS NOT NULL",
                        payout.getIdempotencyKey()))
                .isEqualTo(1);
    }

    // The net rule reads the bank reference's row first, and a refusal for lack of money takes that back.
    @Test
    void aRefusedRecordingLeavesNoBankReferenceBehind() {
        var available = harness.open(shop, "SELLER_AVAILABLE");
        var reference = reference();
        var lateSettle = request("payout-late-settle", shop, debit(available, 50), credit(BANK, 50))
                .setBankReference(reference)
                .build();

        assertThat(harness.post(lateSettle).hasRefusal()).isTrue();

        assertThat(harness.count("SELECT count(*) FROM ledger.bank_movements WHERE bank_reference = ?", reference))
                .isZero();
    }

    @Test
    void acceptance05_aSecondRecordingIsRefusedUntilACorrectionBringsTheNetToZero() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var reference = reference();
        var first = harness.entry(payin(shop, seller, 100, reference));
        var second = payin(shop, seller, 100, reference);
        var before = harness.written();

        assertFails(() -> harness.post(second), Status.Code.FAILED_PRECONDITION, "BANK_REFERENCE_ALREADY_RECORDED");
        assertThat(harness.written()).isEqualTo(before);

        harness.entry(reversal(shop, seller, 100, reference, first.getId(), 100));
        // The same key as the refused call: nothing was stored under it.
        var accepted = harness.entry(second);

        assertThat(accepted.getBankReference()).isEqualTo(reference);
        assertThat(harness.balance(seller)).isEqualTo(100);
    }

    @Test
    void acceptance06_aCorrectionWithAWrongExpectedNetIsRefused() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var reference = reference();
        var first = harness.entry(payin(shop, seller, 100, reference));
        var before = harness.written();

        assertFails(
                () -> harness.post(reversal(shop, seller, 90, reference, first.getId(), 90)),
                Status.Code.FAILED_PRECONDITION,
                "NET_CHANGED");
        // And for a reference with nothing recorded: no row for it may stay.
        var writeOff = request("recon-writeoff", null, debit(SUSPENSE, 100), credit(BANK, 100))
                .setBankReference(reference())
                .setExpectedNetMinor(100)
                .build();
        assertFails(() -> harness.post(writeOff), Status.Code.FAILED_PRECONDITION, "NET_CHANGED");
        assertThat(harness.written()).isEqualTo(before);
    }

    // Acceptance test 7 is in PostingConcurrencyTest.

    @Test
    void acceptance08_theRuntimeRolesCannotUpdateOrDeleteAPostedJournalRow() throws SQLException {
        var seller = harness.open(shop, "SELLER_PENDING");
        var entry = harness.entry(payin(shop, seller, 100, reference()));
        var statements = List.of(
                "UPDATE ledger.journal_entries SET reason = 'x' WHERE id = '" + entry.getId() + "'",
                "DELETE FROM ledger.journal_entries WHERE id = '" + entry.getId() + "'",
                "UPDATE ledger.postings SET amount_minor = 1 WHERE entry_id = '" + entry.getId() + "'",
                "DELETE FROM ledger.postings WHERE entry_id = '" + entry.getId() + "'");
        var roles = List.of(
                new String[] {LedgerUnderTest.PLATFORM, LedgerUnderTest.PLATFORM_PASSWORD},
                new String[] {LedgerUnderTest.TENANT, LedgerUnderTest.TENANT_PASSWORD});

        for (var role : roles) {
            for (var sql : statements) {
                try (var connection = harness.connect(role[0], role[1]);
                        var statement = connection.createStatement()) {
                    assertThatThrownBy(() -> statement.execute(sql))
                            .isInstanceOfSatisfying(
                                    SQLException.class,
                                    e -> assertThat(e.getSQLState()).isEqualTo("42501"));
                }
            }
        }
    }

    @Test
    void entriesOfOneAccountHaveIncreasingIdsInCommitOrderWithinOneMillisecond() {
        var seller = harness.open(shop, "SELLER_PENDING");
        // Twenty readings of the clock, one microsecond apart: all in one millisecond.
        harness.clock.crawlFrom(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));

        var ids = new java.util.ArrayList<String>();
        for (int i = 0; i < 20; i++) {
            ids.add(harness.entry(payin(shop, seller, 1, reference())).getId());
        }

        assertThat(ids)
                .extracting(id -> id.substring(0, 13))
                .containsOnly(ids.get(0).substring(0, 13));
        assertThat(ids).isSorted().doesNotHaveDuplicates();
    }

    @Test
    void acceptance11_aRepeatInTheNextMonthReturnsTheSameEntry() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var request = payin(shop, seller, 100, reference());
        var thisMonth = YearMonth.now(ZoneOffset.UTC);
        var first = harness.entry(request);
        var next = thisMonth.plusMonths(1);
        harness.clock.moveTo(startOf(next).plusSeconds(60));

        var repeat = harness.entry(request);
        var later = harness.entry(payin(shop, seller, 100, reference()));

        assertThat(repeat).isEqualTo(first);
        assertThat(harness.balance(seller)).isEqualTo(200);
        assertThat(entriesIn(thisMonth, first.getId())).isEqualTo(1);
        assertThat(entriesIn(next, later.getId())).isEqualTo(1);
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.postings p JOIN pg_class c ON c.oid = p.tableoid"
                                + " WHERE p.entry_id = ? AND c.relname = ?",
                        UUID.fromString(later.getId()),
                        "postings_" + suffix(next)))
                .isEqualTo(2);
    }

    @Test
    void anEntryForAMonthWithNoPartitionIsRefusedAndWritesNothing() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var request = payin(shop, seller, 100, reference());
        var before = harness.written();
        harness.clock.moveTo(startOf(YearMonth.now(ZoneOffset.UTC).plusMonths(8)));

        var failure = failureOf(() -> harness.post(request));

        assertThat(failure.getStatus().getCode()).isEqualTo(Status.Code.UNAVAILABLE);
        assertThat(failure.getStatus().getDescription()).contains("partition");
        assertThat(harness.written()).isEqualTo(before);
        harness.clock.reset();
        harness.entry(request);
    }

    @Test
    void acceptance14_everyPostingWritesOneOutboxRowWithASeqAndATraceContext() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        var first = harness.entry(payin(shop, seller, 100, reference()));
        var second = harness.entry(payin(shop, seller, 100, reference()));

        var seqs = new java.util.ArrayList<Long>();
        try (var connection = harness.connect(LedgerUnderTest.CHECKER, LedgerUnderTest.CHECKER_PASSWORD);
                var statement = connection.createStatement();
                var rows = statement.executeQuery(
                        "SELECT event_id, seq, aggregate_version, payload, trace_context, published_at"
                                + " FROM ledger.outbox ORDER BY seq")) {
            var events = new java.util.HashMap<String, EntryPosted>();
            while (rows.next()) {
                var event = EntryPosted.parseFrom(rows.getBytes("payload"));
                assertThat(event.getEventId()).isEqualTo(rows.getString("event_id"));
                assertThat(rows.getString("trace_context")).isEqualTo(TRACEPARENT);
                assertThat(rows.getString("published_at")).isNull();
                assertThat(rows.getLong("aggregate_version")).isEqualTo(1);
                assertThat(events.put(event.getEntry().getId(), event)).isNull();
                if (event.getEntry().getId().equals(first.getId())
                        || event.getEntry().getId().equals(second.getId())) {
                    seqs.add(rows.getLong("seq"));
                }
            }
            assertThat(events.get(first.getId()).getEntry()).isEqualTo(first);
            assertThat(events.get(first.getId()).getOccurredAt()).isEqualTo(first.getCreatedAt());
            assertThat(events.get(first.getId()).getAggregateVersion()).isEqualTo(1);
            assertThat(events.get(second.getId()).getEntry()).isEqualTo(second);
        }
        assertThat(seqs).hasSize(2).doesNotHaveDuplicates().isSorted();
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.journal_entries WHERE id = ? AND trace_id = ?",
                        UUID.fromString(first.getId()),
                        "4bf92f3577b34da6a3ce929d0e0e4736"))
                .isEqualTo(1);
    }

    @Test
    void everyPostingOfAMarketplaceEntryCarriesTheMarketplace() {
        var seller = harness.open(shop, "SELLER_PENDING");

        var entry = harness.entry(payin(shop, seller, 100, reference()));

        // Both postings, the one on the platform's bank account too.
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.postings WHERE entry_id = ? AND marketplace_id = ?",
                        UUID.fromString(entry.getId()),
                        shop))
                .isEqualTo(2);
    }

    // The database cannot compare a posting's marketplace with its account's, so the domain refuses it.
    @Test
    void aPostingCannotBeStoredAgainstAnotherMarketplacesAccount() {
        var theirs = harness.open(UUID.randomUUID(), "SELLER_PENDING");
        var mine = harness.open(shop, "SELLER_PENDING");
        var before = harness.written();

        assertFails(
                () -> harness.post(payin(shop, theirs, 100, reference())), Status.Code.PERMISSION_DENIED, "FORBIDDEN");
        assertFails(
                () -> harness.post(request("release", shop, debit(mine, 1), credit(theirs, 1))
                        .build()),
                Status.Code.PERMISSION_DENIED,
                "FORBIDDEN");
        assertFails(
                () -> harness.post(payin(null, mine, 100, reference())),
                Status.Code.INVALID_ARGUMENT,
                "VALIDATION_FAILED");
        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void whatIsNotAnEntryIsInvalidAndWritesNothing() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var valid = payin(shop, seller, 100, reference());
        var before = harness.written();
        var broken = List.of(
                valid.toBuilder().setPostings(1, credit(seller, 99)).build(),
                valid.toBuilder().removePostings(1).build(),
                valid.toBuilder()
                        .setPostings(0, debit(BANK, 0))
                        .setPostings(1, credit(seller, 0))
                        .build(),
                valid.toBuilder().setKind("nothing").build(),
                valid.toBuilder().clearBankReference().build(),
                valid.toBuilder().setMarketplaceId("abc").build(),
                valid.toBuilder()
                        .setEffectiveAt(
                                com.google.protobuf.Timestamp.newBuilder().setNanos(-1))
                        .build(),
                valid.toBuilder()
                        .setKind("payin-reverse")
                        .setIdempotencyKey("payin-reverse:x")
                        .setReversesEntryId(UUID.randomUUID().toString())
                        .setExpectedNetMinor(0)
                        .build(),
                PostEntryRequest.getDefaultInstance());

        for (var request : broken) {
            assertFails(() -> harness.post(request), Status.Code.INVALID_ARGUMENT, "VALIDATION_FAILED");
        }
        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void anUnknownAccountOrReversedEntryIsNotFound() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var reference = reference();
        harness.entry(payin(shop, seller, 100, reference));
        var before = harness.written();

        assertFails(
                () -> harness.post(payin(shop, UUID.randomUUID().toString(), 100, reference())),
                Status.Code.NOT_FOUND,
                "NOT_FOUND");
        assertFails(
                () -> harness.post(
                        reversal(shop, seller, 100, reference, UUID.randomUUID().toString(), 100)),
                Status.Code.NOT_FOUND,
                "NOT_FOUND");
        assertThat(harness.written()).isEqualTo(before);
    }

    @Test
    void aReversalCannotUndoAnotherMarketplacesPayIn() {
        var theirShop = UUID.randomUUID();
        var theirs = harness.open(theirShop, "SELLER_PENDING");
        var mine = harness.funded(shop, "SELLER_PENDING", 100);
        var reference = reference();
        var theirPayIn = harness.entry(payin(theirShop, theirs, 100, reference));
        var before = harness.written();

        assertRefusedReversal(reversal(shop, mine, 100, reference, theirPayIn.getId(), 100), before);
        // Naming no marketplace does not get round it: then no seller account may be in the entry at all.
        assertRefusedReversal(
                request("payin-reverse", null, debit(SUSPENSE, 100), credit(BANK, 100))
                        .setBankReference(reference)
                        .setReversesEntryId(theirPayIn.getId())
                        .setExpectedNetMinor(100)
                        .build(),
                before);
        assertThat(harness.balance(mine)).isEqualTo(100);
    }

    @Test
    void aReversalPointsAtARecording() {
        var seller = harness.funded(shop, "SELLER_PENDING", 100);
        var available = harness.open(shop, "SELLER_AVAILABLE");
        var release = harness.entry(
                request("release", shop, debit(seller, 1), credit(available, 1)).build());
        var reference = reference();
        harness.entry(payin(shop, seller, 100, reference));
        var before = harness.written();

        assertRefusedReversal(reversal(shop, seller, 100, reference, release.getId(), 100), before);
    }

    @Test
    void aReversalHasTheBankReferenceOfTheEntryItReverses() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var one = harness.entry(payin(shop, seller, 100, reference()));
        var other = reference();
        harness.entry(payin(shop, seller, 100, other));
        var before = harness.written();

        assertRefusedReversal(reversal(shop, seller, 100, other, one.getId(), 100), before);
    }

    @Test
    void aCreditThatCameUnmatchedCanBeReversedForTheMarketplaceItWentTo() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var reference = reference();
        var unmatched = harness.entry(request("unmatched", null, debit(BANK, 100), credit(SUSPENSE, 100))
                .setBankReference(reference)
                .build());
        harness.entry(request("suspense-assign", shop, debit(SUSPENSE, 100), credit(seller, 100))
                .build());

        harness.entry(reversal(shop, seller, 100, reference, unmatched.getId(), 100));

        assertThat(harness.balance(seller)).isZero();
    }

    private static void assertRefusedReversal(PostEntryRequest request, List<Long> before) {
        assertFails(() -> harness.post(request), Status.Code.INVALID_ARGUMENT, "VALIDATION_FAILED");
        assertThat(harness.written()).isEqualTo(before);
    }

    private static long entriesIn(YearMonth month, String id) {
        return harness.count(
                "SELECT count(*) FROM ledger.journal_entries e JOIN pg_class c ON c.oid = e.tableoid"
                        + " WHERE e.id = ? AND c.relname = ?",
                UUID.fromString(id),
                "journal_entries_" + suffix(month));
    }

    private static String suffix(YearMonth month) {
        return month.format(DateTimeFormatter.ofPattern("'y'uuuu'm'MM"));
    }

    private static Instant startOf(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }
}
