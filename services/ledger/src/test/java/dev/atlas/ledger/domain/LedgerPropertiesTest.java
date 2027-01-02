package dev.atlas.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.UUID;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.statistics.Statistics;

/** Random requests against a model in memory that does only what the decision says. */
class LedgerPropertiesTest {

    private static final List<MarketplaceId> SHOPS = List.of(Fixtures.SHOP, Fixtures.OTHER_SHOP);
    private static final Currency SGD = Currency.getInstance("SGD");

    enum Mode {
        NEW,
        REPEAT,
        CHANGED_REPEAT
    }

    /** How the postings of a new entry are laid out. */
    enum Shape {
        PLAIN,
        /** Two debits on one account. */
        SPLIT_DEBIT,
        /** Two credits on one account. */
        SPLIT_CREDIT,
        /** A part of the credit goes to the fees of the marketplace. */
        FEE_SPLIT,
        /** The marketplace accounts are those of the other marketplace. */
        FOREIGN
    }

    /** One step. {@code earlier} picks the request to repeat, or the entry to reverse. */
    record Step(
            Mode mode, int recipe, long amount, int reference, int earlier, int expectation, int shop, Shape shape) {}

    private record Recipe(EntryKind kind, AccountType debit, AccountType credit) {}

    private static final List<Recipe> RECIPES = List.of(
            new Recipe(EntryKind.PAYIN, AccountType.BANK_SAFEGUARDING, AccountType.SELLER_PENDING),
            new Recipe(EntryKind.UNMATCHED, AccountType.BANK_SAFEGUARDING, AccountType.SUSPENSE),
            new Recipe(EntryKind.UNMATCHED_DEBIT, AccountType.SUSPENSE, AccountType.BANK_SAFEGUARDING),
            new Recipe(EntryKind.RELEASE, AccountType.SELLER_PENDING, AccountType.SELLER_AVAILABLE),
            new Recipe(EntryKind.PAYOUT_RESERVE, AccountType.SELLER_AVAILABLE, AccountType.PAYOUTS_IN_TRANSIT),
            new Recipe(EntryKind.PAYOUT_SETTLE, AccountType.PAYOUTS_IN_TRANSIT, AccountType.BANK_SAFEGUARDING),
            new Recipe(EntryKind.RECON_WRITEOFF, AccountType.BANK_SAFEGUARDING, AccountType.SUSPENSE));

    /** One more recipe number than the list has: reverse an entry of the journal. */
    private static final int REVERSAL = RECIPES.size();

    private static final class Ledger {
        final Map<AccountId, Account> accounts = new TreeMap<>();
        final Map<String, Long> nets = new HashMap<>();
        final Map<IdempotencyKey, StoredAnswer> answers = new HashMap<>();
        final List<PostedEntry> journal = new ArrayList<>();
        final List<JournalEntry> requests = new ArrayList<>();
        private int keys;

        Ledger() {
            for (var type : AccountType.values()) {
                if (type.mayBeOwnedByThePlatform()) {
                    open(type, Owner.PLATFORM);
                }
                if (type.mayBeOwnedByAMarketplace()) {
                    SHOPS.forEach(shop -> open(type, Owner.of(shop)));
                }
            }
        }

        private void open(AccountType type, Owner owner) {
            var account = new Account(Fixtures.accountId(accounts.size() + 1), type, Money.zero(SGD), owner);
            accounts.put(account.id(), account);
        }

        /** The account of the marketplace, or the platform's when the type has no such account. */
        private AccountId of(AccountType type, MarketplaceId shop) {
            var owner = type.mayBeOwnedByAMarketplace() ? Owner.of(shop) : Owner.PLATFORM;
            return accounts.values().stream()
                    .filter(account -> account.type() == type && account.owner().equals(owner))
                    .findFirst()
                    .orElseThrow()
                    .id();
        }

        JournalEntry request(Step step) {
            if (step.mode() != Mode.NEW && !requests.isEmpty()) {
                var earlier = requests.get(step.earlier() % requests.size());
                return step.mode() == Mode.REPEAT ? earlier : changed(earlier);
            }
            var recordings = journal.stream()
                    .filter(posted -> posted.entry().kind().classification() == EntryKind.Classification.RECORDING)
                    .toList();
            var entry = step.recipe() == REVERSAL && !recordings.isEmpty()
                    ? reversalOf(recordings.get(step.earlier() % recordings.size()))
                    : fresh(step);
            requests.add(entry);
            return entry;
        }

        private JournalEntry fresh(Step step) {
            var recipe = RECIPES.get(step.recipe() % RECIPES.size());
            var shop = SHOPS.get(step.shop());
            var accountsOf = step.shape() == Shape.FOREIGN ? SHOPS.get(1 - step.shop()) : shop;
            var bankReference = "BANK-" + step.reference();
            var expected = OptionalLong.empty();
            if (recipe.kind().classification() == EntryKind.Classification.CORRECTION) {
                // Mostly the true net, sometimes a stale one, never zero.
                long net = nets.getOrDefault(bankReference, 0L);
                long asked = step.expectation() == 0 ? (net == Long.MAX_VALUE ? net - 1 : net + 1) : net;
                expected = OptionalLong.of(asked == 0 ? 1 : asked);
            }
            return new JournalEntry(
                    new IdempotencyKey(recipe.kind().code() + ":" + keys++),
                    Optional.of(shop),
                    recipe.kind(),
                    "",
                    bankReference,
                    expected,
                    Optional.empty(),
                    "",
                    "",
                    Optional.empty(),
                    postings(step, of(recipe.debit(), accountsOf), of(recipe.credit(), accountsOf), accountsOf));
        }

        private List<Posting> postings(Step step, AccountId debit, AccountId credit, MarketplaceId shop) {
            long amount = step.amount();
            var shape = amount < 2 ? Shape.PLAIN : step.shape();
            long part = Math.max(1, amount / 33);
            return switch (shape) {
                case PLAIN, FOREIGN -> List.of(Fixtures.debit(debit, amount), Fixtures.credit(credit, amount));
                case SPLIT_DEBIT ->
                    List.of(
                            Fixtures.debit(debit, amount - amount / 2),
                            Fixtures.credit(credit, amount),
                            Fixtures.debit(debit, amount / 2));
                case SPLIT_CREDIT ->
                    List.of(
                            Fixtures.credit(credit, part),
                            Fixtures.debit(debit, amount),
                            Fixtures.credit(credit, amount - part));
                case FEE_SPLIT ->
                    List.of(
                            Fixtures.debit(debit, amount),
                            Fixtures.credit(credit, amount - part),
                            Fixtures.credit(of(AccountType.MARKETPLACE_FEES, shop), part));
            };
        }

        /** The same postings with the sides swapped. */
        private JournalEntry reversalOf(PostedEntry original) {
            var entry = original.entry();
            var delta = bankDelta(entry).longValueExact();
            var kind = delta > 0 ? EntryKind.PAYIN_REVERSE : EntryKind.SETTLE_REVERSE;
            var mirrored = entry.postings().stream()
                    .map(posting -> new Posting(
                            posting.accountId(),
                            posting.side() == Side.DEBIT ? Side.CREDIT : Side.DEBIT,
                            posting.amount()))
                    .toList();
            return new JournalEntry(
                    new IdempotencyKey(kind.code() + ":" + keys++),
                    entry.marketplaceId(),
                    kind,
                    "",
                    entry.bankReference(),
                    OptionalLong.of(delta),
                    Optional.of(original.id()),
                    "",
                    "",
                    Optional.empty(),
                    mirrored);
        }

        private BigInteger bankDelta(JournalEntry entry) {
            return entry.postings().stream()
                    .filter(p -> accounts.get(p.accountId()).type() == AccountType.BANK_SAFEGUARDING)
                    .map(p -> BigInteger.valueOf(
                            p.side() == Side.DEBIT
                                    ? p.amount().amountMinor()
                                    : -p.amount().amountMinor()))
                    .reduce(BigInteger.ZERO, BigInteger::add);
        }

        private static JournalEntry changed(JournalEntry entry) {
            return new JournalEntry(
                    entry.key(),
                    entry.marketplaceId(),
                    entry.kind(),
                    entry.reference() + "x",
                    entry.bankReference(),
                    entry.expectedNetMinor(),
                    entry.reversesEntryId(),
                    entry.actor(),
                    entry.reason(),
                    entry.effectiveAt(),
                    entry.postings());
        }

        Decision post(JournalEntry entry) {
            var locked = entry.accountsInLockOrder().stream().map(accounts::get).toList();
            long before = nets.getOrDefault(entry.bankReference(), 0L);
            var stamp = new Stamp(
                    new EntryId(new UUID(1, journal.size())), new UUID(2, journal.size()), Fixtures.STAMP.now());
            var decision = PostingDecision.decide(
                    Caller.marketplace(Caller.PAYMENTS, entry.marketplaceId().orElseThrow()),
                    entry,
                    locked,
                    new BankNet.Loaded(entry.bankReference(), before, isReversed(entry)),
                    Optional.ofNullable(answers.get(entry.key())),
                    stamp);
            if (decision instanceof Decision.Posted posted) {
                var classification = entry.kind().classification();
                if (classification == EntryKind.Classification.RECORDING) {
                    assertThat(before).as("net before a recording").isZero();
                } else if (classification == EntryKind.Classification.CORRECTION) {
                    assertThat(entry.expectedNetMinor())
                            .as("net before a correction")
                            .hasValue(before);
                }
                if (entry.kind().isReversal()) {
                    assertThat(isReversed(entry)).as("reversed before").isFalse();
                    assertThat(posted.bankMovement().orElseThrow().netMinor()).isZero();
                }
                posted.accounts().forEach(account -> accounts.put(account.id(), account));
                posted.bankMovement().ifPresent(m -> nets.put(m.bankReference(), m.netMinor()));
                journal.add(posted.entry());
                assertThat(answers.put(posted.answer().key(), posted.answer().answer()))
                        .isNull();
            } else if (decision instanceof Decision.Refused refused) {
                assertThat(answers.put(refused.answer().key(), refused.answer().answer()))
                        .isNull();
            }
            return decision;
        }

        private boolean isReversed(JournalEntry entry) {
            return entry.kind().isReversal()
                    && journal.stream()
                            .anyMatch(posted -> posted.entry().kind().isReversal()
                                    && posted.entry().reversesEntryId().equals(entry.reversesEntryId()));
        }

        List<Object> state() {
            return List.of(Map.copyOf(accounts), Map.copyOf(nets), Map.copyOf(answers), List.copyOf(journal));
        }

        void checkPromises() {
            var sums = new HashMap<AccountId, BigInteger>();
            var bankNets = new HashMap<String, BigInteger>();
            for (var posted : journal) {
                var debits = BigInteger.ZERO;
                var credits = BigInteger.ZERO;
                for (var posting : posted.entry().postings()) {
                    var account = accounts.get(posting.accountId());
                    var amount = BigInteger.valueOf(posting.amount().amountMinor());
                    boolean isDebit = posting.side() == Side.DEBIT;
                    debits = isDebit ? debits.add(amount) : debits;
                    credits = isDebit ? credits : credits.add(amount);
                    sums.merge(
                            account.id(),
                            posting.side() == account.type().normalSide() ? amount : amount.negate(),
                            BigInteger::add);
                    assertThat(account.owner())
                            .isIn(
                                    Owner.PLATFORM,
                                    Owner.of(posted.entry().marketplaceId().orElseThrow()));
                }
                assertThat(debits).as("I1").isEqualTo(credits);
                bankNets.merge(posted.entry().bankReference(), bankDelta(posted.entry()), BigInteger::add);
            }
            for (var account : accounts.values()) {
                assertThat(BigInteger.valueOf(account.balance().amountMinor()))
                        .as("stored balance of " + account.type())
                        .isEqualTo(sums.getOrDefault(account.id(), BigInteger.ZERO));
                if (!account.type().mayGoNegative()) {
                    assertThat(account.balance().amountMinor()).as("I3").isNotNegative();
                }
            }
            bankNets.forEach((reference, net) -> assertThat(BigInteger.valueOf(nets.getOrDefault(reference, 0L)))
                    .as("net of " + reference)
                    .isEqualTo(net));
            assertThat(TrialBalance.of(SGD, accounts.values()).difference())
                    .as("I4")
                    .isEqualTo(Money.zero(SGD));
        }
    }

    @Property(tries = 500)
    void thePromisesHoldAfterEveryStep(@ForAll("steps") List<Step> steps) {
        var ledger = new Ledger();
        var firstAnswers = new HashMap<IdempotencyKey, StoredAnswer>();

        for (var step : steps) {
            var request = ledger.request(step);
            var before = ledger.state();
            var known = ledger.answers.get(request.key());

            var decision = ledger.post(request);
            Statistics.label("outcome")
                    .collect(decision.getClass().getSimpleName())
                    .coverage(coverage -> {
                        coverage.check("Posted").percentage(share -> share > 10);
                        coverage.check("Refused").percentage(share -> share > 5);
                    });
            if (decision instanceof Decision.Posted) {
                boolean large =
                        request.postings().stream().anyMatch(p -> p.amount().amountMinor() > Long.MAX_VALUE / 4);
                Statistics.label("posted")
                        .collect(request.kind().isReversal(), request.postings().size() > 2, large)
                        .coverage(coverage -> {
                            coverage.checkQuery(q -> (boolean) q.get(0)).percentage(share -> share > 1);
                            coverage.checkQuery(q -> (boolean) q.get(1)).percentage(share -> share > 10);
                            coverage.checkQuery(q -> (boolean) q.get(2)).percentage(share -> share > 1);
                        });
            }

            ledger.checkPromises();
            if (!(decision instanceof Decision.Posted || decision instanceof Decision.Refused)) {
                assertThat(ledger.state()).isEqualTo(before);
            }
            if (decision instanceof Decision.Refused) {
                assertThat(ledger.accounts).isEqualTo(before.get(0));
                assertThat(ledger.nets).isEqualTo(before.get(1));
            }
            if (known != null) {
                var expected = !known.requestHash().equals(RequestHash.of(request))
                        ? new Decision.Conflict()
                        : switch (known) {
                            case StoredAnswer.Accepted accepted -> new Decision.Replay(accepted.entryId());
                            case StoredAnswer.Refused refused -> new Decision.ReplayRefusal(refused.reason());
                        };
                assertThat(decision).isEqualTo(expected);
            }
            ledger.answers.forEach((key, answer) ->
                    assertThat(firstAnswers.computeIfAbsent(key, k -> answer)).isEqualTo(answer));
        }
    }

    // From two postings up to the most an entry may have: one debit, and the rest credits.
    @Property
    void anEntryOfAnyAllowedSizeIsAccepted(@ForAll("creditAmounts") List<Long> amounts) {
        var postings = new ArrayList<Posting>();
        postings.add(Fixtures.debit(
                Fixtures.BANK, amounts.stream().mapToLong(Long::longValue).sum()));
        amounts.forEach(amount -> postings.add(Fixtures.credit(Fixtures.SELLER, amount)));

        assertThat(Fixtures.entry(EntryKind.PAYIN, Optional.of(Fixtures.SHOP), postings)
                        .postings())
                .isEqualTo(postings);
    }

    @Provide
    Arbitrary<List<Long>> creditAmounts() {
        return Arbitraries.longs().between(1, 1_000_000).list().ofMinSize(1).ofMaxSize(99);
    }

    @Provide
    Arbitrary<List<Step>> steps() {
        return Combinators.combine(
                        Arbitraries.frequency(
                                Tuple.of(6, Mode.NEW), Tuple.of(2, Mode.REPEAT), Tuple.of(1, Mode.CHANGED_REPEAT)),
                        Arbitraries.integers().between(0, REVERSAL),
                        Arbitraries.frequency(
                                Tuple.of(4, 1L),
                                Tuple.of(4, 50L),
                                Tuple.of(4, 100L),
                                Tuple.of(4, 150L),
                                Tuple.of(1, Long.MAX_VALUE),
                                Tuple.of(1, Long.MAX_VALUE - 1),
                                Tuple.of(1, Long.MAX_VALUE / 2 + 1)),
                        Arbitraries.integers().between(1, 3),
                        Arbitraries.integers().between(0, 1000),
                        Arbitraries.integers().between(0, 4),
                        Arbitraries.integers().between(0, SHOPS.size() - 1),
                        Arbitraries.frequency(
                                Tuple.of(4, Shape.PLAIN),
                                Tuple.of(2, Shape.SPLIT_DEBIT),
                                Tuple.of(2, Shape.SPLIT_CREDIT),
                                Tuple.of(2, Shape.FEE_SPLIT),
                                Tuple.of(1, Shape.FOREIGN)))
                .as(Step::new)
                .list()
                .ofMinSize(1)
                .ofMaxSize(60);
    }
}
