package dev.atlas.ledger.integration;

import static dev.atlas.ledger.integration.PostingHarness.credit;
import static dev.atlas.ledger.integration.PostingHarness.debit;
import static dev.atlas.ledger.integration.PostingHarness.payin;
import static dev.atlas.ledger.integration.PostingHarness.reference;
import static dev.atlas.ledger.integration.PostingHarness.request;
import static dev.atlas.ledger.integration.PostingHarness.reversal;
import static org.assertj.core.api.Assertions.assertThat;

import dev.atlas.contracts.ledger.v1.PostEntryRequest;
import dev.atlas.contracts.ledger.v1.PostEntryResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.ShrinkingMode;
import net.jqwik.api.Tuple;
import net.jqwik.api.lifecycle.AfterContainer;
import net.jqwik.api.lifecycle.BeforeContainer;

/**
 * Random sequences of entries, repeats and refusals against the real database. A model in memory says what each call
 * must answer, and after each sequence I1 to I4 are recomputed from the rows.
 */
class PostingPropertiesTest {

    private static PostingHarness harness;

    @BeforeContainer
    static void start() {
        harness = PostingHarness.start();
    }

    @AfterContainer
    static void stop() {
        if (harness != null) {
            harness.close();
        }
    }

    enum Kind {
        PAY_IN,
        REVERSE,
        REVERSE_WRONG_NET,
        RELEASE,
        RESERVE,
        REPEAT,
        CHANGED_REPEAT
    }

    /** {@code pick} chooses a bank reference, or an earlier call to repeat. */
    record Step(Kind kind, long amount, int pick) {}

    @Provide
    Arbitrary<List<Step>> steps() {
        var step = Combinators.combine(
                        Arbitraries.frequency(
                                Tuple.of(4, Kind.PAY_IN),
                                Tuple.of(3, Kind.REVERSE),
                                Tuple.of(1, Kind.REVERSE_WRONG_NET),
                                Tuple.of(3, Kind.RELEASE),
                                Tuple.of(3, Kind.RESERVE),
                                Tuple.of(3, Kind.REPEAT),
                                Tuple.of(1, Kind.CHANGED_REPEAT)),
                        Arbitraries.longs().between(1, 100),
                        Arbitraries.integers().between(0, 1_000))
                .as(Step::new);
        return step.list().ofMinSize(5).ofMaxSize(30);
    }

    // Shrinking would replay sequences against a database that keeps what the failing one wrote.
    @Property(tries = 20, shrinking = ShrinkingMode.OFF)
    void theBooksStayRightAfterAnySequence(@ForAll("steps") List<Step> steps) {
        var books = new Books();
        for (var step : steps) {
            books.apply(step);
        }
        assertThat(harness.balance(books.pending)).isEqualTo(books.pendingBalance);
        assertThat(harness.balance(books.available)).isEqualTo(books.availableBalance);
        harness.assertBooksAreRight();
    }

    /** One seller of its own, and what the ledger must hold for it. */
    private static final class Books {

        private final UUID shop = UUID.randomUUID();
        private final String pending = harness.open(shop, "SELLER_PENDING");
        private final String available = harness.open(shop, "SELLER_AVAILABLE");
        private final String transit = harness.open(shop, "PAYOUTS_IN_TRANSIT");
        private final List<String> references = List.of(reference(), reference(), reference());
        private final HashMap<String, Long> nets = new HashMap<>();
        private final HashMap<String, String> recordedBy = new HashMap<>();
        private final List<PostEntryRequest> answered = new ArrayList<>();
        private final HashMap<String, PostEntryResponse> answers = new HashMap<>();
        private long pendingBalance;
        private long availableBalance;

        void apply(Step step) {
            var reference = references.get(step.pick() % references.size());
            long net = nets.getOrDefault(reference, 0L);
            switch (step.kind()) {
                case PAY_IN -> {
                    var request = payin(shop, pending, step.amount(), reference);
                    if (net != 0) {
                        refusedAsNotStored(request, "BANK_REFERENCE_ALREADY_RECORDED");
                    } else {
                        var response = accepted(request);
                        nets.put(reference, step.amount());
                        recordedBy.put(reference, response.getEntry().getId());
                        pendingBalance += step.amount();
                    }
                }
                case REVERSE, REVERSE_WRONG_NET -> reverse(step, reference, net);
                case RELEASE -> {
                    var request = request(
                                    "release", shop, debit(pending, step.amount()), credit(available, step.amount()))
                            .build();
                    if (step.amount() > pendingBalance) {
                        refused(request);
                    } else {
                        accepted(request);
                        pendingBalance -= step.amount();
                        availableBalance += step.amount();
                    }
                }
                case RESERVE -> {
                    var request = request(
                                    "payout-reserve",
                                    shop,
                                    debit(available, step.amount()),
                                    credit(transit, step.amount()))
                            .build();
                    if (step.amount() > availableBalance) {
                        refused(request);
                    } else {
                        accepted(request);
                        availableBalance -= step.amount();
                    }
                }
                case REPEAT -> {
                    if (!answered.isEmpty()) {
                        var earlier = answered.get(step.pick() % answered.size());
                        assertThat(harness.post(earlier)).isEqualTo(answers.get(earlier.getIdempotencyKey()));
                    }
                }
                case CHANGED_REPEAT -> {
                    if (!answered.isEmpty()) {
                        var changed = answered.get(step.pick() % answered.size()).toBuilder()
                                .setReason("changed")
                                .build();
                        assertFails(changed, "IDEMPOTENCY_CONFLICT");
                    }
                }
            }
        }

        private void reverse(Step step, String reference, long net) {
            var original = recordedBy.get(reference);
            if (original == null) {
                return;
            }
            boolean wrong = step.kind() == Kind.REVERSE_WRONG_NET || net == 0;
            long expected = wrong ? net + step.amount() : net;
            var request = reversal(shop, pending, expected, reference, original, expected);
            if (wrong) {
                refusedAsNotStored(request, "NET_CHANGED");
            } else if (expected > pendingBalance) {
                refused(request);
            } else {
                accepted(request);
                nets.put(reference, 0L);
                pendingBalance -= expected;
            }
        }

        private PostEntryResponse accepted(PostEntryRequest request) {
            var response = harness.post(request);
            assertThat(response.hasEntry()).as(request.getIdempotencyKey()).isTrue();
            remember(request, response);
            return response;
        }

        private void refused(PostEntryRequest request) {
            var response = harness.post(request);
            assertThat(response.hasRefusal()).as(request.getIdempotencyKey()).isTrue();
            remember(request, response);
        }

        private void remember(PostEntryRequest request, PostEntryResponse response) {
            answered.add(request);
            answers.put(request.getIdempotencyKey(), response);
        }

        private void refusedAsNotStored(PostEntryRequest request, String reason) {
            var before = harness.written();
            assertFails(request, reason);
            assertThat(harness.written()).isEqualTo(before);
        }

        private static void assertFails(PostEntryRequest request, String reason) {
            var failure = PostingHarness.failureOf(() -> harness.post(request));
            assertThat(PostingHarness.reasonOf(failure)).isEqualTo(reason);
        }
    }
}
