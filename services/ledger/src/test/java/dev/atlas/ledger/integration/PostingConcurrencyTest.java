package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.BANK;
import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static dev.atlas.ledger.integration.PostingHarness.request;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.ListEntriesRequest;
import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.contracts.ledger.v1.PostEntryResponse;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Many calls at once, each on its own thread, released together. */
class PostingConcurrencyTest {

    private static final int POSTERS = 32;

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

    private long deadlocksBefore;
    private long deadlocksLoggedBefore;

    @BeforeEach
    void countDeadlocks() {
        deadlocksBefore = deadlocks();
        deadlocksLoggedBefore = deadlocksLogged();
    }

    // The posters retry, so a deadlock would not show in what they get back.
    @AfterEach
    void noDeadlockAndTheBooksStayRight() throws InterruptedException {
        harness.clock.reset();
        // The log has a deadlock at once. The server's counter follows a little later.
        Thread.sleep(1_500);
        assertThat(deadlocksLogged()).as("deadlocks in the server's log").isEqualTo(deadlocksLoggedBefore);
        assertThat(deadlocks()).as("pg_stat_database.deadlocks").isEqualTo(deadlocksBefore);
        harness.assertBooksAreRight();
    }

    @Test
    void acceptance07_concurrentPostersCannotOverdrawAnAccount() throws Exception {
        for (int round = 0; round < 5; round++) {
            var available = harness.funded(shop, "SELLER_AVAILABLE", 1_000);
            var transit = harness.open(shop, "PAYOUTS_IN_TRANSIT");

            var answers = atOnce(POSTERS, poster -> {
                var payout = request("payout-reserve", shop, debit(available, 100), credit(transit, 100))
                        .build();
                return () -> postUntilAnswered(payout);
            });

            assertThat(answers.stream().filter(PostEntryResponse::hasEntry)).hasSize(10);
            assertThat(answers.stream().filter(PostEntryResponse::hasRefusal)).hasSize(POSTERS - 10);
            assertThat(harness.balance(available)).isZero();
            assertThat(harness.balance(transit)).isEqualTo(1_000);
        }
    }

    @Test
    void twoCallsWithOneKeyMakeOneEntryAndGetTheSameAnswer() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        for (int round = 0; round < 50; round++) {
            var request = payin(shop, seller, 10, reference());

            var answers = atOnce(2, caller -> () -> postUntilAnswered(request));

            assertThat(answers.get(0).hasEntry()).isTrue();
            assertThat(answers.get(1)).isEqualTo(answers.get(0));
            assertThat(entries(request)).isEqualTo(1);
        }
        assertThat(harness.balance(seller)).isEqualTo(500);
    }

    @Test
    void manyCallsWithOneKeyMakeOneEntry() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        var request = payin(shop, seller, 10, reference());

        var answers = atOnce(POSTERS, caller -> () -> postUntilAnswered(request));

        assertThat(answers).containsOnly(answers.get(0));
        assertThat(entries(request)).isEqualTo(1);
        assertThat(harness.balance(seller)).isEqualTo(10);
    }

    // The money is there for one of the two calls. A second decision would refuse, and answer the key twice.
    @Test
    void twoCallsWithOneKeyThatCanBePaidOnceBothGetTheEntry() throws Exception {
        for (int round = 0; round < 25; round++) {
            var available = harness.funded(shop, "SELLER_AVAILABLE", 10);
            var transit = harness.open(shop, "PAYOUTS_IN_TRANSIT");
            var payout = request("payout-reserve", shop, debit(available, 10), credit(transit, 10))
                    .build();

            var answers = atOnce(2, caller -> () -> postUntilAnswered(payout));

            assertThat(answers.get(0).hasEntry()).isTrue();
            assertThat(answers.get(1)).isEqualTo(answers.get(0));
            assertThat(harness.balance(available)).isZero();
        }
    }

    @Test
    void entriesThatLockTwoAccountsInOppositeRequestOrderDoNotDeadlock() throws Exception {
        var pending = harness.funded(shop, "SELLER_PENDING", 100_000);
        var available = harness.funded(shop, "SELLER_AVAILABLE", 100_000);
        var posted = new AtomicInteger();

        atOnce(16, worker -> () -> {
            for (int i = 0; i < 25; i++) {
                // Half the calls name one account first, half the other.
                var entry = worker % 2 == 0
                        ? request("release", shop, debit(pending, 1), credit(available, 1))
                        : request("release", shop, debit(available, 1), credit(pending, 1));
                // A busy answer is possible here: PostgreSQL does not queue the waiters for a row that is rewritten
                // all the time, and one can wait until its statement times out. A deadlock is counted below.
                assertThat(postUntilAnswered(entry.build()).hasEntry()).isTrue();
                posted.incrementAndGet();
            }
            return null;
        });

        assertThat(posted).hasValue(400);
        assertThat(harness.balance(pending)).isEqualTo(100_000);
        assertThat(harness.balance(available)).isEqualTo(100_000);
    }

    @Test
    void concurrentRecordingsForOneBankReferenceAreAcceptedOnce() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        for (int round = 0; round < 20; round++) {
            var reference = reference();
            var bankBefore = harness.balance(BANK);

            var codes = atOnce(16, caller -> {
                var recording = payin(shop, seller, 10, reference);
                return () -> {
                    try {
                        return postUntilAnswered(recording).hasEntry() ? Status.Code.OK : Status.Code.UNKNOWN;
                    } catch (StatusRuntimeException e) {
                        assertThat(PostingHarness.reasonOf(e)).isEqualTo("BANK_REFERENCE_ALREADY_RECORDED");
                        return e.getStatus().getCode();
                    }
                };
            });

            assertThat(codes.stream().filter(Status.Code.OK::equals)).hasSize(1);
            assertThat(codes.stream().filter(Status.Code.FAILED_PRECONDITION::equals))
                    .hasSize(15);
            assertThat(harness.balance(BANK)).isEqualTo(bankBefore + 10);
        }
    }

    // A reader keeps the last id it saw and asks for what comes after it. An entry that committed with a lower id
    // than one already seen would be lost to it for good. On the database's own clock, which can step back.
    @Test
    void aReaderPagingByAccountWhileEntriesArePostedMissesNone() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");

        var seen = pageWhilePosting(seller, posted -> {});

        assertThat(seen).hasSize(200).doesNotHaveDuplicates().isSorted();
    }

    @Test
    void aReaderPagingByAccountMissesNoneWhileTheClockStepsBack() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        var start = Instant.now().plusSeconds(1);
        harness.clock.crawlFrom(start);

        var seen = pageWhilePosting(seller, posted -> {
            if (posted % 50 == 0) {
                harness.clock.crawlFrom(start.minusMillis(2L * posted));
            }
        });

        assertThat(seen).hasSize(200).doesNotHaveDuplicates().isSorted();
        // The clock did step back under the posters: some ids carry a later time than their entry.
        assertThat(harness.count(
                        "SELECT count(*) FROM ledger.journal_entries e JOIN ledger.postings p"
                                + " ON p.entry_id = e.id WHERE p.account_id = ?::uuid AND"
                                + " ('x' || left(replace(e.id::text, '-', ''), 12))::bit(48)::bigint"
                                + " > extract(epoch FROM e.created_at) * 1000 + 50",
                        seller))
                .isPositive();
    }

    /**
     * Eight posters put 200 entries on the account while a reader pages on from the last id it saw. Returns what the
     * reader saw.
     */
    private List<String> pageWhilePosting(String seller, IntConsumer afterEachPost) throws Exception {
        var posted = new AtomicInteger();
        // Without it the reader would wait for ever for the entries of a poster that gave up.
        var failed = new AtomicBoolean();

        var results = atOnce(9, worker -> () -> {
            var seen = new ArrayList<String>();
            if (worker > 0) {
                boolean finished = false;
                try {
                    for (int i = 0; i < 25; i++) {
                        assertThat(postUntilAnswered(payin(shop, seller, 1, reference()))
                                        .hasEntry())
                                .isTrue();
                        afterEachPost.accept(posted.incrementAndGet());
                    }
                    finished = true;
                } finally {
                    if (!finished) {
                        failed.set(true);
                    }
                }
                return seen;
            }
            var cursor = "";
            boolean last = false;
            while (!last) {
                // Read once more after the last writer has finished.
                last = posted.get() == 200 || failed.get();
                var page = harness.stub()
                        .listEntries(ListEntriesRequest.newBuilder()
                                .setAccountId(seller)
                                .setLimit(200)
                                .setCursor(cursor)
                                .build());
                for (var entry : page.getEntriesList()) {
                    seen.add(entry.getId());
                    cursor = entry.getId();
                }
            }
            return seen;
        });

        return results.get(0);
    }

    @Test
    void aCorrectionThatRacesARecordingLeavesTheNetRight() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        for (int round = 0; round < 20; round++) {
            var reference = reference();
            var recorded = harness.entry(payin(shop, seller, 10, reference));
            var correction = PostingHarness.reversal(shop, seller, 10, reference, recorded.getId(), 10);
            var again = payin(shop, seller, 10, reference);

            var accepted = atOnce(2, caller -> () -> {
                try {
                    return postUntilAnswered(caller == 0 ? correction : again).hasEntry();
                } catch (StatusRuntimeException e) {
                    // Only the recording may lose the race: it came before the correction.
                    assertThat(caller).isEqualTo(1);
                    assertThat(PostingHarness.reasonOf(e)).isEqualTo("BANK_REFERENCE_ALREADY_RECORDED");
                    return false;
                }
            });

            assertThat(accepted.get(0)).isTrue();
            assertThat(harness.count("SELECT net_minor FROM ledger.bank_movements WHERE bank_reference = ?", reference))
                    .isEqualTo(accepted.get(1) ? 10 : 0);
        }
    }

    @Test
    void oneKeyWithTwoBodiesAtOnceIsAnsweredForOneOfThemOnly() throws Exception {
        var seller = harness.open(shop, "SELLER_PENDING");
        for (int round = 0; round < 20; round++) {
            var one = payin(shop, seller, 10, reference());
            var other = one.toBuilder().setReason("another body").build();

            var answers = atOnce(8, caller -> () -> {
                var request = caller % 2 == 0 ? one : other;
                try {
                    return postUntilAnswered(request).getEntry().getReason();
                } catch (StatusRuntimeException e) {
                    assertThat(e.getStatus().getCode()).isEqualTo(Status.Code.ALREADY_EXISTS);
                    assertThat(PostingHarness.reasonOf(e)).isEqualTo("IDEMPOTENCY_CONFLICT");
                    return "conflict";
                }
            });

            // The four callers of one body got the entry, and the four of the other a conflict.
            assertThat(answers.stream().filter("conflict"::equals)).hasSize(4);
            assertThat(answers.stream()
                            .filter(answer -> !answer.equals("conflict"))
                            .distinct())
                    .hasSize(1);
            assertThat(entries(one)).isEqualTo(1);
        }
    }

    /** As a caller does: a busy or unavailable ledger wrote nothing it did not store, so the same call is sent again. */
    private static PostEntryResponse postUntilAnswered(PostEntryRequest request) throws InterruptedException {
        StatusRuntimeException last = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            try {
                return harness.post(request);
            } catch (StatusRuntimeException e) {
                var code = e.getStatus().getCode();
                if (code != Status.Code.ABORTED && code != Status.Code.UNAVAILABLE) {
                    throw e;
                }
                last = e;
                Thread.sleep(50);
            }
        }
        throw last;
    }

    private static <T> List<T> atOnce(int threads, IntFunction<Callable<T>> call)
            throws InterruptedException, ExecutionException {
        var barrier = new CyclicBarrier(threads);
        try (var executor = Executors.newFixedThreadPool(threads)) {
            var calls = new ArrayList<Future<T>>();
            for (int i = 0; i < threads; i++) {
                var task = call.apply(i);
                calls.add(executor.submit(() -> {
                    barrier.await(60, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            var results = new ArrayList<T>();
            for (var future : calls) {
                results.add(future.get());
            }
            return results;
        }
    }

    private static long entries(PostEntryRequest request) {
        return harness.count(
                "SELECT count(*) FROM ledger.journal_entries WHERE idempotency_key = ?", request.getIdempotencyKey());
    }

    private static long deadlocksLogged() {
        return harness.database.getLogs().split("deadlock detected", -1).length - 1L;
    }

    private static long deadlocks() {
        return harness.count("SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()");
    }
}
