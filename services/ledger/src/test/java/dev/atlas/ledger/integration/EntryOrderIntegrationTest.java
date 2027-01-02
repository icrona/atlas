package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static dev.atlas.ledger.integration.PostingHarness.request;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.Entry;
import dev.atlas.contracts.ledger.v1.ListEntriesRequest;
import dev.atlas.ledger.domain.EntryId;
import java.sql.SQLException;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The ids of one account's entries rise in the order of posting, whatever the database's clock does. */
class EntryOrderIntegrationTest {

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
    void theClockRunsAgainAndTheBooksAreRight() {
        harness.clock.reset();
        harness.assertBooksAreRight();
    }

    @Test
    void anEntryPostedAfterTheClockSteppedBackIsStillAfterTheCursor() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var start = Instant.now().plusSeconds(1);
        harness.clock.crawlFrom(start);
        var first = harness.entry(payin(shop, seller, 1, reference()));
        harness.clock.crawlFrom(start.minusMillis(100));
        var second = harness.entry(payin(shop, seller, 1, reference()));

        var page = harness.stub()
                .listEntries(ListEntriesRequest.newBuilder()
                        .setAccountId(seller)
                        .setCursor(first.getId())
                        .build());

        assertThat(page.getEntriesList()).extracting(Entry::getId).containsExactly(second.getId());
        // The time of the entry stays what the clock said, behind the time in its id.
        assertThat(createdAt(second)).isBefore(createdAt(first));
    }

    // One entry leaves its id as the last one of two accounts. Entries on one of each then share that floor.
    @Test
    void entriesOnOtherAccountsWithOneFloorGetTheirOwnIds() {
        var pending = harness.funded(shop, "SELLER_PENDING", 10);
        var available = harness.funded(shop, "SELLER_AVAILABLE", 10);
        var fees = harness.open(shop, "MARKETPLACE_FEES");
        var transit = harness.open(shop, "PAYOUTS_IN_TRANSIT");
        var start = Instant.now().plusSeconds(1);
        harness.clock.crawlFrom(start);
        var shared = harness.entry(request("release", shop, debit(pending, 1), credit(available, 1))
                .build());
        harness.clock.crawlFrom(start.minusSeconds(1));

        var one = harness.entry(
                request("release", shop, debit(pending, 1), credit(fees, 1)).build());
        var other = harness.entry(request("payout-reserve", shop, debit(available, 1), credit(transit, 1))
                .build());

        assertThat(one.getId()).isGreaterThan(shared.getId()).isNotEqualTo(other.getId());
        assertThat(other.getId()).isGreaterThan(shared.getId());
    }

    // The id follows its floor into the next month, and created_at stays in the month the clock says.
    @Test
    void anEntryPostedAfterTheClockSteppedBackOverAMonthGoesToTheMonthOfItsId() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var nextMonth = YearMonth.now(ZoneOffset.UTC).plusMonths(1);
        var start = nextMonth.atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        harness.clock.crawlFrom(start);
        var first = harness.entry(payin(shop, seller, 1, reference()));
        harness.clock.crawlFrom(start.minusSeconds(1));

        var second = harness.entry(payin(shop, seller, 1, reference()));

        assertThat(second.getId()).isGreaterThan(first.getId());
        assertThat(createdAt(second)).isBefore(start);
        var partition = "journal_entries_y%04dm%02d".formatted(nextMonth.getYear(), nextMonth.getMonthValue());
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.journal_entries WHERE id = ?::uuid AND tableoid = ?::regclass",
                        second.getId(),
                        "ledger." + partition))
                .isEqualTo(1);
    }

    @Test
    void theDatabaseSortsAnIdAboveItsFloor() throws SQLException {
        var random = new Random(1);
        var ids = new ArrayList<UUID>();
        var floor = EntryId.parse("7fffffff-ffff-7fff-bfff-fffffffffff0");
        // Across the sign bit of both halves and both carries.
        for (int i = 0; i < 100; i++) {
            ids.add(floor.value());
            var low = new EntryId(new UUID(0x7000L, (random.nextLong() >>> 2) | Long.MIN_VALUE));
            floor = low.above(Optional.of(floor));
        }

        try (var connection = harness.connect(LedgerUnderTest.CHECKER, LedgerUnderTest.CHECKER_PASSWORD);
                var statement = connection.prepareStatement("SELECT x FROM unnest(?) AS x ORDER BY x")) {
            var shuffled = new ArrayList<>(ids);
            java.util.Collections.shuffle(shuffled, random);
            statement.setArray(1, connection.createArrayOf("uuid", shuffled.toArray()));
            var sorted = new ArrayList<UUID>();
            try (var result = statement.executeQuery()) {
                while (result.next()) {
                    sorted.add(result.getObject(1, UUID.class));
                }
            }
            assertThat(sorted).isEqualTo(ids);
        }
    }

    private static Instant createdAt(Entry entry) {
        return Instant.ofEpochSecond(
                entry.getCreatedAt().getSeconds(), entry.getCreatedAt().getNanos());
    }
}
