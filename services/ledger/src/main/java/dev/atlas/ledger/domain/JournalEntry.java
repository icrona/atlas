package dev.atlas.ledger.domain;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * One balanced movement of money, as asked for. It holds the rules that need no account; {@link PostingDecision} checks
 * the rest. Absent text is the empty string, as on the wire.
 */
public record JournalEntry(
        IdempotencyKey key,
        Optional<MarketplaceId> marketplaceId,
        EntryKind kind,
        String reference,
        String bankReference,
        OptionalLong expectedNetMinor,
        Optional<EntryId> reversesEntryId,
        String actor,
        String reason,
        Optional<Instant> effectiveAt,
        List<Posting> postings) {

    /**
     * The bank reference is a primary key of {@code bank_movements}. The bank's own reference is at most 64 characters.
     * A derived reference (a repeated statement line) adds the statement date and the line number, so the ledger allows
     * 128.
     */
    static final int MAX_BANK_REFERENCE_LENGTH = 128;

    /**
     * One statement writes an entry while its accounts are locked, and a statement has a time limit. An entry too large
     * for it could never be posted.
     */
    static final int MAX_POSTINGS = 100;

    public JournalEntry {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(marketplaceId, "marketplaceId");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(expectedNetMinor, "expectedNetMinor");
        Objects.requireNonNull(reversesEntryId, "reversesEntryId");
        Objects.requireNonNull(effectiveAt, "effectiveAt");
        for (var text : List.of(reference, bankReference, actor, reason)) {
            check(Text.isStorable(text), "Text has a character that cannot be stored");
        }
        check(
                bankReference.length() <= MAX_BANK_REFERENCE_LENGTH,
                "A bank reference is at most " + MAX_BANK_REFERENCE_LENGTH + " characters");
        var prefix = kind.code() + ":";
        check(
                key.value().startsWith(prefix) && key.value().length() > prefix.length(),
                "The key must start with the kind and a colon, and go on");
        if (kind.classification() != EntryKind.Classification.INTERNAL) {
            check(!bankReference.isBlank(), "A recording or a correction carries a bank reference");
        }
        check(
                expectedNetMinor.isPresent() == (kind.classification() == EntryKind.Classification.CORRECTION),
                "A correction, and only a correction, carries the net it expects");
        // With zero allowed, a bank reference with nothing recorded could be "corrected".
        check(expectedNetMinor.orElse(1) != 0, "A correction never expects a net of zero: there is nothing to correct");
        check(!kind.isReversal() || reversesEntryId.isPresent(), "A reversal points at the entry it reverses");
        // A pointer says "reversed". On another kind it would undo nothing, and the real reversal would be the second.
        check(kind.isReversal() || reversesEntryId.isEmpty(), "Only a reversal points at an entry");
        postings = List.copyOf(postings);
        checkBalance(postings);
    }

    /** The accounts to lock, each once, in the one order that every caller uses. */
    public List<AccountId> accountsInLockOrder() {
        return postings.stream().map(Posting::accountId).distinct().sorted().toList();
    }

    private static void checkBalance(List<Posting> postings) {
        check(postings.size() >= 2, "An entry has at least two postings");
        check(postings.size() <= MAX_POSTINGS, "An entry has at most " + MAX_POSTINGS + " postings");
        var currency = postings.getFirst().amount().currency();
        long debits = 0;
        long credits = 0;
        for (var posting : postings) {
            check(posting.amount().currency().equals(currency), "An entry has one currency");
            check(posting.amount().isPositive(), "An amount is above zero");
            try {
                if (posting.side() == Side.DEBIT) {
                    debits = Math.addExact(debits, posting.amount().amountMinor());
                } else {
                    credits = Math.addExact(credits, posting.amount().amountMinor());
                }
            } catch (ArithmeticException e) {
                throw new InvalidEntryException("The total of the entry is out of range");
            }
        }
        check(debits == credits, "Debits must equal credits");
    }

    private static void check(boolean holds, String rule) {
        if (!holds) {
            throw new InvalidEntryException(rule);
        }
    }
}
