package dev.atlas.ledger.domain;

import static dev.atlas.ledger.domain.Fixtures.AVAILABLE;
import static dev.atlas.ledger.domain.Fixtures.BANK;
import static dev.atlas.ledger.domain.Fixtures.SELLER;
import static dev.atlas.ledger.domain.Fixtures.SHOP;
import static dev.atlas.ledger.domain.Fixtures.credit;
import static dev.atlas.ledger.domain.Fixtures.debit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class JournalEntryTest {

    private static final List<Posting> BALANCED = List.of(debit(BANK, 100), credit(SELLER, 100));

    private static JournalEntry entry(String key, EntryKind kind, String bankReference, OptionalLong expected) {
        return new JournalEntry(
                new IdempotencyKey(key),
                Optional.of(SHOP),
                kind,
                "",
                bankReference,
                expected,
                kind.isReversal() ? Optional.of(Fixtures.REVERSED) : Optional.empty(),
                "",
                "",
                Optional.empty(),
                BALANCED);
    }

    private static void refused(List<Posting> postings, String rule) {
        assertThatThrownBy(() -> Fixtures.entry(EntryKind.PAYIN, Optional.of(SHOP), postings))
                .isInstanceOf(InvalidEntryException.class)
                .hasMessageContaining(rule);
    }

    @Test
    void anEntryHasAtMostAHundredPostings() {
        var postings = new ArrayList<Posting>();
        postings.add(debit(BANK, 99));
        postings.addAll(Collections.nCopies(99, credit(SELLER, 1)));

        assertThat(Fixtures.entry(EntryKind.PAYIN, Optional.of(SHOP), postings).postings())
                .hasSize(100);
        postings.set(0, debit(BANK, 100));
        postings.add(credit(SELLER, 1));
        refused(postings, "at most 100 postings");
    }

    @Test
    void needsTwoPostings() {
        refused(List.of(), "two postings");
        refused(List.of(debit(BANK, 100)), "two postings");
    }

    @Test
    void needsDebitsEqualToCredits() {
        refused(List.of(debit(BANK, 100), credit(SELLER, 99)), "Debits");
        refused(List.of(debit(BANK, 100), debit(SELLER, 100)), "Debits");

        var split = List.of(debit(BANK, 100), credit(SELLER, 97), credit(AVAILABLE, 3));
        assertThat(Fixtures.entry(EntryKind.PAYIN, Optional.of(SHOP), split).postings())
                .isEqualTo(split);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void needsAmountsAboveZero(long amount) {
        refused(List.of(debit(BANK, amount), credit(SELLER, amount)), "above zero");
    }

    @Test
    void needsOneCurrency() {
        refused(List.of(debit(BANK, 1), new Posting(SELLER, Side.CREDIT, Money.of(1, "USD"))), "one currency");
    }

    @Test
    void refusesATotalThatDoesNotFit() {
        var max = Long.MAX_VALUE;
        refused(List.of(debit(BANK, max), debit(BANK, max), credit(SELLER, max), credit(SELLER, max)), "range");
        refused(List.of(debit(BANK, 1), credit(SELLER, max), credit(SELLER, max)), "range");
    }

    @Test
    void keepsItsOwnCopyOfThePostings() {
        var postings = new ArrayList<>(BALANCED);
        var entry = Fixtures.entry(EntryKind.PAYIN, Optional.of(SHOP), postings);
        postings.clear();

        assertThat(entry.postings()).isEqualTo(BALANCED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"payin", "payin:", "release:1", "payin-reverse:1", "x payin:1"})
    void needsAKeyThatStartsWithTheKind(String key) {
        assertThatThrownBy(() -> entry(key, EntryKind.PAYIN, "B", OptionalLong.empty()))
                .isInstanceOf(InvalidEntryException.class)
                .hasMessageContaining("key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "\0ab", "a\0b", "a\ud800b"})
    void refusesAKeyThatIsBlankOrCannotBeStored(String key) {
        assertThatThrownBy(() -> new IdempotencyKey(key)).isInstanceOf(InvalidEntryException.class);
    }

    @Test
    void limitsTheLengthOfAKeyAndABankReference() {
        var key = "payin:" + "k".repeat(194);
        var bankReference = "B".repeat(128);

        assertThat(entry(key, EntryKind.PAYIN, bankReference, OptionalLong.empty())
                        .bankReference())
                .isEqualTo(bankReference);
        assertThatThrownBy(() -> new IdempotencyKey(key + "k"))
                .isInstanceOf(InvalidEntryException.class)
                .hasMessageContaining("200");
        assertThatThrownBy(() -> entry(key, EntryKind.PAYIN, bankReference + "B", OptionalLong.empty()))
                .isInstanceOf(InvalidEntryException.class)
                .hasMessageContaining("128");
    }

    @Test
    void aKeyIsItsText() {
        assertThat(new IdempotencyKey("payin:1")).hasToString("payin:1");
        assertThatThrownBy(() -> new IdempotencyKey(null)).isInstanceOf(InvalidEntryException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\0b", "a\udc00"})
    void refusesTextThatCannotBeStored(String text) {
        assertThatThrownBy(() -> entry("payin:1", EntryKind.PAYIN, text, OptionalLong.empty()))
                .isInstanceOf(InvalidEntryException.class)
                .hasMessageContaining("stored");
    }

    @ParameterizedTest
    @EnumSource(EntryKind.class)
    void asksForABankReferenceAndAnExpectedNetByClass(EntryKind kind) {
        var key = kind.code() + ":1";
        var correction = kind.classification() == EntryKind.Classification.CORRECTION;
        var right = correction ? OptionalLong.of(5) : OptionalLong.empty();
        var wrong = correction ? OptionalLong.empty() : OptionalLong.of(5);

        assertThat(entry(key, kind, "B", right).kind()).isEqualTo(kind);
        assertThatThrownBy(() -> entry(key, kind, "B", wrong))
                .isInstanceOf(InvalidEntryException.class)
                .hasMessageContaining("expects");
        if (kind.classification() == EntryKind.Classification.INTERNAL) {
            assertThat(entry(key, kind, "", right).bankReference()).isEmpty();
        } else {
            assertThatThrownBy(() -> entry(key, kind, " ", right))
                    .isInstanceOf(InvalidEntryException.class)
                    .hasMessageContaining("bank reference");
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = EntryKind.class,
            names = {"PAYIN_REVERSE", "SETTLE_REVERSE"})
    void needsTheEntryThatAReversalReverses(EntryKind kind) {
        assertThatThrownBy(() -> new JournalEntry(
                        new IdempotencyKey(kind.code() + ":1"),
                        Optional.of(SHOP),
                        kind,
                        "",
                        "B",
                        OptionalLong.of(100),
                        Optional.empty(),
                        "",
                        "",
                        Optional.empty(),
                        BALANCED))
                .isInstanceOf(InvalidEntryException.class)
                .hasMessageContaining("reverses");
    }

    @ParameterizedTest
    @EnumSource(
            value = EntryKind.class,
            mode = EnumSource.Mode.EXCLUDE,
            names = {"PAYIN_REVERSE", "SETTLE_REVERSE"})
    void refusesAPointerOnAnythingButAReversal(EntryKind kind) {
        var correction = kind.classification() == EntryKind.Classification.CORRECTION;
        assertThatThrownBy(() -> new JournalEntry(
                        new IdempotencyKey(kind.code() + ":1"),
                        Optional.of(SHOP),
                        kind,
                        "",
                        "B",
                        correction ? OptionalLong.of(100) : OptionalLong.empty(),
                        Optional.of(Fixtures.REVERSED),
                        "",
                        "",
                        Optional.empty(),
                        BALANCED))
                .isInstanceOf(InvalidEntryException.class)
                .hasMessageContaining("Only a reversal");
    }

    @Test
    void listsItsAccountsOnceInLockOrder() {
        var entry = Fixtures.entry(
                EntryKind.PAYIN, credit(AVAILABLE, 1), credit(SELLER, 1), debit(BANK, 1), debit(BANK, 1));

        assertThat(entry.accountsInLockOrder()).containsExactly(BANK, SELLER, AVAILABLE);
    }
}
