package dev.atlas.ledger.domain;

import static dev.atlas.ledger.domain.Fixtures.AVAILABLE;
import static dev.atlas.ledger.domain.Fixtures.BANK;
import static dev.atlas.ledger.domain.Fixtures.OTHER_SELLER;
import static dev.atlas.ledger.domain.Fixtures.OTHER_SHOP;
import static dev.atlas.ledger.domain.Fixtures.SELLER;
import static dev.atlas.ledger.domain.Fixtures.SHOP;
import static dev.atlas.ledger.domain.Fixtures.STAMP;
import static dev.atlas.ledger.domain.Fixtures.SUSPENSE;
import static dev.atlas.ledger.domain.Fixtures.available;
import static dev.atlas.ledger.domain.Fixtures.bank;
import static dev.atlas.ledger.domain.Fixtures.credit;
import static dev.atlas.ledger.domain.Fixtures.debit;
import static dev.atlas.ledger.domain.Fixtures.entry;
import static dev.atlas.ledger.domain.Fixtures.expecting;
import static dev.atlas.ledger.domain.Fixtures.otherSeller;
import static dev.atlas.ledger.domain.Fixtures.seller;
import static dev.atlas.ledger.domain.Fixtures.sgd;
import static dev.atlas.ledger.domain.Fixtures.suspense;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class PostingDecisionTest {

    private static final Caller PAYMENTS = Caller.marketplace("payments", SHOP);
    private static final Caller PLATFORM = Caller.platform("payments");

    private static final JournalEntry PAYIN = entry(EntryKind.PAYIN, debit(BANK, 100), credit(SELLER, 100));
    private static final JournalEntry REVERSE =
            expecting(entry(EntryKind.PAYIN_REVERSE, debit(SELLER, 100), credit(BANK, 100)), 100);
    private static final JournalEntry RELEASE = entry(EntryKind.RELEASE, debit(SELLER, 100), credit(AVAILABLE, 100));

    private static Decision decide(JournalEntry entry, OptionalLong net, Account... accounts) {
        return PostingDecision.decide(PAYMENTS, entry, List.of(accounts), net, Optional.empty(), STAMP);
    }

    private static void rejected(Decision decision, Decision.Rejection rejection) {
        assertThat(decision)
                .isInstanceOfSatisfying(
                        Decision.Rejected.class, r -> assertThat(r.rejection()).isEqualTo(rejection));
    }

    @Test
    void postsAPayIn() {
        var decision = decide(PAYIN, OptionalLong.empty(), bank(5), seller(7));

        var posted = new PostedEntry(STAMP.entryId(), PAYIN, STAMP.now());
        assertThat(decision)
                .isEqualTo(new Decision.Posted(
                        posted,
                        List.of(bank(105), seller(107)),
                        Optional.of(new BankMovement("BANK-1", 100)),
                        new AnswerRow(PAYIN.key(), new StoredAnswer.Accepted(RequestHash.of(PAYIN), STAMP.entryId())),
                        new EntryPosted(STAMP.eventId(), posted, 1, STAMP.now())));
    }

    @Test
    void postsAnInternalEntryWithNoBankMovement() {
        var decision = decide(RELEASE, OptionalLong.empty(), seller(100), available(0));

        assertThat(decision).isInstanceOfSatisfying(Decision.Posted.class, posted -> {
            assertThat(posted.accounts()).containsExactly(seller(0), available(100));
            assertThat(posted.bankMovement()).isEmpty();
        });
    }

    @Test
    void addsUpSeveralPostingsOnOneAccountBeforeItChecksTheLimit() {
        var entry = entry(
                EntryKind.RELEASE, debit(SELLER, 100), credit(SELLER, 100), debit(AVAILABLE, 5), credit(AVAILABLE, 5));

        assertThat(decide(entry, OptionalLong.empty(), seller(0), available(0))).isInstanceOf(Decision.Posted.class);
    }

    @Test
    void refusesAnOverdraftAndStoresTheRefusal() {
        var decision = decide(RELEASE, OptionalLong.empty(), seller(99), available(0));

        var refusal = new StoredAnswer.Refused(RequestHash.of(RELEASE), RefusalReason.INSUFFICIENT_FUNDS);
        assertThat(decision).isEqualTo(new Decision.Refused(new AnswerRow(RELEASE.key(), refusal)));
        assertThat(((Decision.Refused) decision).reason()).isEqualTo(RefusalReason.INSUFFICIENT_FUNDS);
    }

    @Test
    void letsTheBankAccountAndSuspenseGoBelowZero() {
        var entry = entry(EntryKind.UNMATCHED_DEBIT, debit(SUSPENSE, 100), credit(BANK, 100));

        assertThat(decide(entry, OptionalLong.empty(), bank(0), suspense(0)))
                .isInstanceOfSatisfying(Decision.Posted.class, posted -> {
                    assertThat(posted.accounts()).containsExactly(bank(-100), suspense(-100));
                    assertThat(posted.bankMovement()).contains(new BankMovement("BANK-1", -100));
                });
    }

    @Test
    void acceptsARecordingOnlyAtANetOfZero() {
        assertThat(decide(PAYIN, OptionalLong.of(0), bank(0), seller(0))).isInstanceOf(Decision.Posted.class);
        for (long net : new long[] {100, -100, 1}) {
            rejected(
                    decide(PAYIN, OptionalLong.of(net), bank(0), seller(0)),
                    Decision.Rejection.BANK_REFERENCE_ALREADY_RECORDED);
        }
    }

    @Test
    void acceptsACorrectionOnlyAtTheNetItExpects() {
        assertThat(decide(REVERSE, OptionalLong.of(100), bank(100), seller(100)))
                .isInstanceOfSatisfying(
                        Decision.Posted.class,
                        posted -> assertThat(posted.bankMovement()).contains(new BankMovement("BANK-1", 0)));
        rejected(decide(REVERSE, OptionalLong.of(0), bank(100), seller(100)), Decision.Rejection.NET_CHANGED);
        rejected(decide(REVERSE, OptionalLong.of(101), bank(100), seller(100)), Decision.Rejection.NET_CHANGED);
        rejected(decide(REVERSE, OptionalLong.empty(), bank(100), seller(100)), Decision.Rejection.NET_CHANGED);
    }

    @Test
    void aCorrectionNeedsARowEvenWhenItExpectsZero() {
        var entry = expecting(entry(EntryKind.RECON_WRITEOFF, debit(SELLER, 100), credit(BANK, 100)), 0);

        rejected(decide(entry, OptionalLong.empty(), bank(100), seller(100)), Decision.Rejection.NET_CHANGED);
        assertThat(decide(entry, OptionalLong.of(0), bank(100), seller(100))).isInstanceOf(Decision.Posted.class);
    }

    @Test
    void aReversalMovesExactlyTheExpectedNetBack() {
        // The wrong direction would double the movement, and a part of it would leave a rest.
        var again = entry(EntryKind.PAYIN_REVERSE, debit(BANK, 100), credit(SELLER, 100));
        var part = entry(EntryKind.PAYIN_REVERSE, debit(SELLER, 60), credit(BANK, 60));
        var more = entry(EntryKind.SETTLE_REVERSE, debit(BANK, 101), credit(SELLER, 101));

        rejected(decide(again, OptionalLong.of(100), bank(100), seller(100)), Decision.Rejection.VALIDATION_FAILED);
        rejected(decide(part, OptionalLong.of(100), bank(100), seller(100)), Decision.Rejection.VALIDATION_FAILED);
        rejected(
                decide(expecting(more, -100), OptionalLong.of(-100), bank(0), seller(0)),
                Decision.Rejection.VALIDATION_FAILED);
    }

    @Test
    void aWriteOffNeedNotMoveTheExpectedNet() {
        var part = entry(EntryKind.RECON_WRITEOFF, debit(BANK, 1), credit(SUSPENSE, 1));

        assertThat(decide(part, OptionalLong.of(100), bank(100), suspense(0))).isInstanceOf(Decision.Posted.class);
    }

    @Test
    void checksTheNetBeforeTheLimits() {
        rejected(decide(REVERSE, OptionalLong.of(1), bank(0), seller(0)), Decision.Rejection.NET_CHANGED);
        var settle = entry(EntryKind.PAYOUT_SETTLE, debit(SELLER, 100), credit(BANK, 100));
        rejected(
                decide(settle, OptionalLong.of(1), bank(0), seller(0)),
                Decision.Rejection.BANK_REFERENCE_ALREADY_RECORDED);
        assertThat(decide(settle, OptionalLong.empty(), bank(0), seller(0))).isInstanceOf(Decision.Refused.class);
    }

    @Test
    void tiesTheBankAccountToRecordingsAndCorrections() {
        var internalOnBank = entry(EntryKind.RELEASE, debit(BANK, 1), credit(SELLER, 1));
        var recordingOffBank = entry(EntryKind.PAYIN, debit(SELLER, 1), credit(AVAILABLE, 1));
        var bankToBank = entry(EntryKind.PAYIN, debit(BANK, 1), credit(BANK, 1));

        rejected(
                decide(internalOnBank, OptionalLong.empty(), bank(0), seller(0)), Decision.Rejection.VALIDATION_FAILED);
        rejected(
                decide(recordingOffBank, OptionalLong.empty(), seller(9), available(0)),
                Decision.Rejection.VALIDATION_FAILED);
        rejected(decide(bankToBank, OptionalLong.empty(), bank(0)), Decision.Rejection.VALIDATION_FAILED);
    }

    @Test
    void takesAStoredEntryAsTheAnswerWhateverTheNetAndTheBalancesSayNow() {
        var stored = Optional.<StoredAnswer>of(new StoredAnswer.Accepted(RequestHash.of(PAYIN), STAMP.entryId()));

        var decision = PostingDecision.decide(
                PAYMENTS, PAYIN, List.of(bank(0), seller(0)), OptionalLong.of(100), stored, STAMP);

        assertThat(decision).isEqualTo(new Decision.Replay(STAMP.entryId()));
        assertThat(PostingDecision.answerWithoutPosting(PAYMENTS, PAYIN, stored))
                .contains(decision);
    }

    @Test
    void repeatsAStoredRefusalEvenWhenMoneyHasArrived() {
        var stored = Optional.<StoredAnswer>of(
                new StoredAnswer.Refused(RequestHash.of(RELEASE), RefusalReason.INSUFFICIENT_FUNDS));

        var decision = PostingDecision.decide(
                PAYMENTS, RELEASE, List.of(seller(500), available(0)), OptionalLong.empty(), stored, STAMP);

        assertThat(decision).isEqualTo(new Decision.ReplayRefusal(RefusalReason.INSUFFICIENT_FUNDS));
    }

    @Test
    void refusesAKeyUsedForAnotherRequest() {
        var other = RequestHash.of(RELEASE);

        for (StoredAnswer answer : List.of(
                new StoredAnswer.Accepted(other, STAMP.entryId()),
                new StoredAnswer.Refused(other, RefusalReason.INSUFFICIENT_FUNDS))) {
            assertThat(PostingDecision.answerWithoutPosting(PAYMENTS, PAYIN, Optional.of(answer)))
                    .contains(new Decision.Conflict());
        }
    }

    @Test
    void goesOnWhenTheKeyHasNoAnswer() {
        assertThat(PostingDecision.answerWithoutPosting(PAYMENTS, PAYIN, Optional.empty()))
                .isEmpty();
    }

    @Test
    void letsOnlyPaymentsPostAndTellsOthersNothingAboutAKey() {
        var stored = Optional.<StoredAnswer>of(new StoredAnswer.Accepted(RequestHash.of(PAYIN), STAMP.entryId()));

        for (var caller : List.of(
                Caller.platform("recon"),
                Caller.platform("edge-api"),
                Caller.marketplace("edge-api", SHOP),
                Caller.marketplace("payments", OTHER_SHOP))) {
            rejected(
                    PostingDecision.answerWithoutPosting(caller, PAYIN, stored).orElseThrow(),
                    Decision.Rejection.FORBIDDEN);
            rejected(
                    PostingDecision.decide(
                            caller, PAYIN, List.of(bank(0), seller(0)), OptionalLong.empty(), Optional.empty(), STAMP),
                    Decision.Rejection.FORBIDDEN);
        }
    }

    @Test
    void letsPaymentsPostWithPlatformScope() {
        assertThat(PostingDecision.decide(
                        PLATFORM, PAYIN, List.of(bank(0), seller(0)), OptionalLong.empty(), Optional.empty(), STAMP))
                .isInstanceOf(Decision.Posted.class);
    }

    @Test
    void forbidsAnAccountOfAnotherMarketplace() {
        var entry = entry(EntryKind.RELEASE, debit(SELLER, 1), credit(OTHER_SELLER, 1));

        rejected(decide(entry, OptionalLong.empty(), seller(9), otherSeller(0)), Decision.Rejection.FORBIDDEN);
        rejected(
                PostingDecision.decide(
                        PLATFORM,
                        entry,
                        List.of(seller(9), otherSeller(0)),
                        OptionalLong.empty(),
                        Optional.empty(),
                        STAMP),
                Decision.Rejection.FORBIDDEN);
    }

    @Test
    void forbidsAForeignAccountWhenTheEntryNamesNoMarketplace() {
        var entry = entry(EntryKind.UNMATCHED, Optional.empty(), List.of(debit(BANK, 1), credit(OTHER_SELLER, 1)));

        rejected(decide(entry, OptionalLong.empty(), bank(0), otherSeller(0)), Decision.Rejection.FORBIDDEN);
    }

    @Test
    void neverSpansTwoMarketplacesAndNeverHidesOne() {
        var two = entry(EntryKind.RELEASE, Optional.empty(), List.of(debit(SELLER, 1), credit(OTHER_SELLER, 1)));
        var unnamed = entry(EntryKind.PAYIN, Optional.empty(), PAYIN.postings());

        for (var caller : List.of(PLATFORM)) {
            rejected(
                    PostingDecision.decide(
                            caller,
                            two,
                            List.of(seller(9), otherSeller(0)),
                            OptionalLong.empty(),
                            Optional.empty(),
                            STAMP),
                    Decision.Rejection.VALIDATION_FAILED);
        }
        rejected(decide(unnamed, OptionalLong.empty(), bank(0), seller(0)), Decision.Rejection.VALIDATION_FAILED);
    }

    @Test
    void takesAnEntryOnPlatformAccountsWithNoMarketplace() {
        var entry = entry(EntryKind.UNMATCHED, Optional.empty(), List.of(debit(BANK, 1), credit(SUSPENSE, 1)));

        assertThat(PostingDecision.decide(
                        PLATFORM, entry, List.of(bank(0), suspense(0)), OptionalLong.empty(), Optional.empty(), STAMP))
                .isInstanceOf(Decision.Posted.class);
    }

    @Test
    void forbidsAnAccountWhoseOwnerWasNotLoaded() {
        var unloaded = new Account(SELLER, AccountType.SELLER_PENDING, sgd(0));

        rejected(decide(PAYIN, OptionalLong.empty(), bank(0), unloaded), Decision.Rejection.FORBIDDEN);
    }

    @Test
    void refusesAnUnknownAccount() {
        rejected(decide(PAYIN, OptionalLong.empty(), bank(0)), Decision.Rejection.UNKNOWN_ACCOUNT);
    }

    @Test
    void refusesAPostingInAnotherCurrencyThanItsAccount() {
        var inDollars = new Account(SELLER, AccountType.SELLER_PENDING, Money.of(0, "USD"), Owner.of(SHOP));

        rejected(decide(PAYIN, OptionalLong.empty(), bank(0), inDollars), Decision.Rejection.VALIDATION_FAILED);
    }

    @Test
    void refusesABalanceOrANetThatDoesNotFit() {
        rejected(
                decide(PAYIN, OptionalLong.empty(), bank(0), seller(Long.MAX_VALUE)),
                Decision.Rejection.VALIDATION_FAILED);
        var correction =
                expecting(entry(EntryKind.RECON_WRITEOFF, debit(BANK, 1), credit(SUSPENSE, 1)), Long.MAX_VALUE);
        rejected(
                decide(correction, OptionalLong.of(Long.MAX_VALUE), bank(0), suspense(0)),
                Decision.Rejection.VALIDATION_FAILED);
        assertThat(decide(PAYIN, OptionalLong.empty(), bank(0), seller(Long.MAX_VALUE - 100)))
                .isInstanceOf(Decision.Posted.class);
    }

    @Test
    void refusesForLackOfMoneyEvenWhenAnotherBalanceWouldNotFit() {
        var entry = entry(EntryKind.PAYIN, debit(BANK, 2), credit(SELLER, 1), credit(AVAILABLE, 1));
        var overdrawn = entry(EntryKind.PAYOUT_SETTLE, debit(AVAILABLE, 1), credit(BANK, 1));

        rejected(
                decide(entry, OptionalLong.empty(), bank(Long.MAX_VALUE), seller(0), available(0)),
                Decision.Rejection.VALIDATION_FAILED);
        assertThat(decide(overdrawn, OptionalLong.empty(), bank(Long.MIN_VALUE), available(0)))
                .isInstanceOf(Decision.Refused.class);
    }

    @Test
    void insistsOnTheLockOrder() {
        assertThatThrownBy(() -> decide(PAYIN, OptionalLong.empty(), seller(0), bank(0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ascending");
        assertThatThrownBy(() -> decide(PAYIN, OptionalLong.empty(), bank(0), bank(0), seller(0)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ascending");
    }
}
