package dev.atlas.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;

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
import net.jqwik.api.statistics.Statistics;

/** Random requests against a model in memory that does only what the decision says. */
class LedgerPropertiesTest {

    private static final MarketplaceId SHOP = Fixtures.SHOP;
    private static final Currency SGD = Currency.getInstance("SGD");

    enum Mode {
        NEW,
        REPEAT,
        CHANGED_REPEAT
    }

    /** One step: which recipe, how much, which bank reference, and for a repeat which earlier request. */
    record Step(Mode mode, int recipe, long amount, int reference, int earlier, int expectation) {}

    private record Recipe(EntryKind kind, AccountType debit, AccountType credit) {}

    private static final List<Recipe> RECIPES = List.of(
            new Recipe(EntryKind.PAYIN, AccountType.BANK_SAFEGUARDING, AccountType.SELLER_PENDING),
            new Recipe(EntryKind.UNMATCHED, AccountType.BANK_SAFEGUARDING, AccountType.SUSPENSE),
            new Recipe(EntryKind.UNMATCHED_DEBIT, AccountType.SUSPENSE, AccountType.BANK_SAFEGUARDING),
            new Recipe(EntryKind.RELEASE, AccountType.SELLER_PENDING, AccountType.SELLER_AVAILABLE),
            new Recipe(EntryKind.PAYOUT_RESERVE, AccountType.SELLER_AVAILABLE, AccountType.PAYOUTS_IN_TRANSIT),
            new Recipe(EntryKind.PAYOUT_SETTLE, AccountType.PAYOUTS_IN_TRANSIT, AccountType.BANK_SAFEGUARDING),
            new Recipe(EntryKind.PAYIN_REVERSE, AccountType.SELLER_PENDING, AccountType.BANK_SAFEGUARDING),
            new Recipe(EntryKind.SETTLE_REVERSE, AccountType.BANK_SAFEGUARDING, AccountType.SELLER_AVAILABLE),
            new Recipe(EntryKind.RECON_WRITEOFF, AccountType.BANK_SAFEGUARDING, AccountType.SUSPENSE));

    private static final class Ledger {
        final Map<AccountId, Account> accounts = new TreeMap<>();
        final Map<String, Long> nets = new HashMap<>();
        final Map<IdempotencyKey, StoredAnswer> answers = new HashMap<>();
        final List<PostedEntry> journal = new ArrayList<>();
        final List<JournalEntry> requests = new ArrayList<>();
        private int keys;

        Ledger() {
            int number = 1;
            for (var type : AccountType.values()) {
                var owner = type.mayBeOwnedByThePlatform() ? Owner.PLATFORM : Owner.of(SHOP);
                var account = new Account(Fixtures.accountId(number++), type, Money.zero(SGD), owner);
                accounts.put(account.id(), account);
            }
        }

        AccountId of(AccountType type) {
            return accounts.values().stream()
                    .filter(account -> account.type() == type)
                    .findFirst()
                    .orElseThrow()
                    .id();
        }

        JournalEntry request(Step step) {
            if (step.mode() != Mode.NEW && !requests.isEmpty()) {
                var earlier = requests.get(step.earlier() % requests.size());
                return step.mode() == Mode.REPEAT ? earlier : changed(earlier);
            }
            var recipe = RECIPES.get(step.recipe());
            var bankReference = "BANK-" + step.reference();
            var correction = recipe.kind().classification() == EntryKind.Classification.CORRECTION;
            // Mostly the true net, sometimes a stale one.
            long expected = nets.getOrDefault(bankReference, 0L) + (step.expectation() == 0 ? 1 : 0);
            expected = expected == 0 ? 1 : expected;
            var entry = new JournalEntry(
                    new IdempotencyKey(recipe.kind().code() + ":" + keys++),
                    Optional.of(SHOP),
                    recipe.kind(),
                    "",
                    bankReference,
                    correction ? OptionalLong.of(expected) : OptionalLong.empty(),
                    recipe.kind().isReversal() ? Optional.of(Fixtures.REVERSED) : Optional.empty(),
                    "",
                    "",
                    Optional.empty(),
                    List.of(
                            Fixtures.debit(of(recipe.debit()), step.amount()),
                            Fixtures.credit(of(recipe.credit()), step.amount())));
            requests.add(entry);
            return entry;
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
            var net = nets.containsKey(entry.bankReference())
                    ? OptionalLong.of(nets.get(entry.bankReference()))
                    : OptionalLong.empty();
            var stamp = new Stamp(
                    new EntryId(new UUID(1, journal.size())), new UUID(2, journal.size()), Fixtures.STAMP.now());
            var decision = PostingDecision.decide(
                    Caller.marketplace(Caller.PAYMENTS, SHOP),
                    entry,
                    locked,
                    net,
                    Optional.ofNullable(answers.get(entry.key())),
                    stamp);
            if (decision instanceof Decision.Posted posted) {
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

        List<Object> state() {
            return List.of(Map.copyOf(accounts), Map.copyOf(nets), Map.copyOf(answers), List.copyOf(journal));
        }

        void checkPromises() {
            var sums = new HashMap<AccountId, Long>();
            var bankNets = new HashMap<String, Long>();
            for (var posted : journal) {
                long debits = 0;
                long credits = 0;
                for (var posting : posted.entry().postings()) {
                    var account = accounts.get(posting.accountId());
                    long amount = posting.amount().amountMinor();
                    boolean isDebit = posting.side() == Side.DEBIT;
                    debits += isDebit ? amount : 0;
                    credits += isDebit ? 0 : amount;
                    sums.merge(
                            account.id(), posting.side() == account.type().normalSide() ? amount : -amount, Long::sum);
                    if (account.type() == AccountType.BANK_SAFEGUARDING) {
                        bankNets.merge(posted.entry().bankReference(), isDebit ? amount : -amount, Long::sum);
                    }
                }
                assertThat(debits).as("I1").isEqualTo(credits);
            }
            for (var account : accounts.values()) {
                assertThat(account.balance().amountMinor())
                        .as("stored balance of " + account.type())
                        .isEqualTo(sums.getOrDefault(account.id(), 0L));
                if (!account.type().mayGoNegative()) {
                    assertThat(account.balance().amountMinor()).as("I3").isNotNegative();
                }
            }
            assertThat(nets).as("net per bank reference").isEqualTo(bankNets);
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
            Statistics.collect(decision.getClass().getSimpleName());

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

    @Provide
    Arbitrary<List<Step>> steps() {
        return Combinators.combine(
                        Arbitraries.frequency(
                                net.jqwik.api.Tuple.of(6, Mode.NEW),
                                net.jqwik.api.Tuple.of(2, Mode.REPEAT),
                                net.jqwik.api.Tuple.of(1, Mode.CHANGED_REPEAT)),
                        Arbitraries.integers().between(0, RECIPES.size() - 1),
                        Arbitraries.of(1L, 50L, 100L, 150L),
                        Arbitraries.integers().between(1, 3),
                        Arbitraries.integers().between(0, 1000),
                        Arbitraries.integers().between(0, 4))
                .as(Step::new)
                .list()
                .ofMinSize(1)
                .ofMaxSize(60);
    }
}
