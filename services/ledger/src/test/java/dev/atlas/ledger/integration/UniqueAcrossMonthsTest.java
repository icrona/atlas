package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.assertFails;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static org.assertj.core.api.Assertions.assertThat;

import io.grpc.Status;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A key and a bank reference stay unique across the months the journal is partitioned by. Each test has a database of
 * its own: an entry of next month on {@code BANK_SAFEGUARDING} keeps every later id on that account above it, so the
 * first entry of another test would no longer lie in this month.
 */
class UniqueAcrossMonthsTest {

    private final UUID shop = UUID.randomUUID();
    private final YearMonth thisMonth = YearMonth.now(ZoneOffset.UTC);
    private final YearMonth nextMonth = thisMonth.plusMonths(1);

    private PostingHarness harness;

    @BeforeEach
    void start() {
        harness = PostingHarness.start();
    }

    @AfterEach
    void stop() {
        if (harness != null) {
            try {
                harness.clock.reset();
                harness.assertBooksAreRight();
            } finally {
                harness.close();
            }
        }
    }

    @Test
    void aBankReferenceRecordedInOneMonthIsRefusedASecondRecordingInTheNextMonth() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var reference = reference();
        var first = harness.entry(payin(shop, seller, 100, reference));
        moveToNextMonth();
        var before = harness.written();

        assertFails(
                () -> harness.post(payin(shop, seller, 100, reference)),
                Status.Code.FAILED_PRECONDITION,
                "BANK_REFERENCE_ALREADY_RECORDED");

        assertThat(harness.written()).isEqualTo(before);
        assertThat(harness.balance(seller)).isEqualTo(100);
        assertThat(entriesIn(thisMonth, first.getId())).isEqualTo(1);
        // The clock did move: an entry posted now is in the next month's partition.
        var later = harness.entry(payin(shop, seller, 100, reference()));
        assertThat(entriesIn(nextMonth, later.getId())).isEqualTo(1);
    }

    @Test
    void anIdempotencyKeyReplayedInTheNextMonthGetsTheFirstAnswerAndMakesNoSecondEntry() {
        var seller = harness.open(shop, "SELLER_PENDING");
        var request = payin(shop, seller, 100, reference());
        var first = harness.post(request);
        assertThat(entriesIn(thisMonth, first.getEntry().getId())).isEqualTo(1);
        moveToNextMonth();
        var before = harness.written();

        var replay = harness.post(request);

        assertThat(replay).isEqualTo(first);
        assertThat(harness.written()).isEqualTo(before);
        assertThat(harness.balance(seller)).isEqualTo(100);
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.journal_entries WHERE idempotency_key = ?",
                        request.getIdempotencyKey()))
                .isEqualTo(1);
    }

    // The migration made the partitions of this month and the next two.
    private void moveToNextMonth() {
        harness.clock.moveTo(startOf(nextMonth).plusSeconds(60));
    }

    private long entriesIn(YearMonth month, String id) {
        return harness.count(
                "SELECT count(*) FROM ledger.journal_entries e JOIN pg_class c ON c.oid = e.tableoid"
                        + " WHERE e.id = ? AND c.relname = ?",
                UUID.fromString(id),
                "journal_entries_" + month.format(DateTimeFormatter.ofPattern("'y'uuuu'm'MM")));
    }

    private static Instant startOf(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }
}
