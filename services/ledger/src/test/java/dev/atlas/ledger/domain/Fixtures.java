package dev.atlas.ledger.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

final class Fixtures {

    static final MarketplaceId SHOP = MarketplaceId.parse("11111111-1111-7111-8111-111111111111");
    static final MarketplaceId OTHER_SHOP = MarketplaceId.parse("33333333-3333-7333-8333-333333333333");

    static final AccountId BANK = accountId(1);
    static final AccountId SUSPENSE = accountId(2);
    static final AccountId SELLER = accountId(10);
    static final AccountId AVAILABLE = accountId(11);
    static final AccountId OTHER_SELLER = accountId(20);

    static final Stamp STAMP = new Stamp(
            EntryId.parse("01900000-0000-7000-8000-000000000001"),
            UUID.fromString("01900000-0000-7000-8000-000000000002"),
            Instant.parse("2027-01-02T03:04:05Z"));

    static final EntryId REVERSED = EntryId.parse("01900000-0000-7000-8000-000000000003");

    private Fixtures() {}

    static AccountId accountId(int number) {
        return AccountId.parse("00000000-0000-7000-8000-%012x".formatted(number));
    }

    static Money sgd(long minor) {
        return Money.of(minor, "SGD");
    }

    static Posting debit(AccountId id, long minor) {
        return new Posting(id, Side.DEBIT, sgd(minor));
    }

    static Posting credit(AccountId id, long minor) {
        return new Posting(id, Side.CREDIT, sgd(minor));
    }

    static Account bank(long minor) {
        return new Account(BANK, AccountType.BANK_SAFEGUARDING, sgd(minor), Owner.PLATFORM);
    }

    static Account suspense(long minor) {
        return new Account(SUSPENSE, AccountType.SUSPENSE, sgd(minor), Owner.PLATFORM);
    }

    static Account seller(long minor) {
        return new Account(SELLER, AccountType.SELLER_PENDING, sgd(minor), Owner.of(SHOP));
    }

    static Account available(long minor) {
        return new Account(AVAILABLE, AccountType.SELLER_AVAILABLE, sgd(minor), Owner.of(SHOP));
    }

    static Account otherSeller(long minor) {
        return new Account(OTHER_SELLER, AccountType.SELLER_PENDING, sgd(minor), Owner.of(OTHER_SHOP));
    }

    /** A valid entry of the shop. A correction expects a net of 100 unless told otherwise. */
    static JournalEntry entry(EntryKind kind, Posting... postings) {
        return entry(kind, Optional.of(SHOP), List.of(postings));
    }

    static JournalEntry entry(EntryKind kind, Optional<MarketplaceId> marketplace, List<Posting> postings) {
        var correction = kind.classification() == EntryKind.Classification.CORRECTION;
        return new JournalEntry(
                new IdempotencyKey(kind.code() + ":1"),
                marketplace,
                kind,
                "order-1",
                "BANK-1",
                correction ? OptionalLong.of(100) : OptionalLong.empty(),
                kind.isReversal() ? Optional.of(REVERSED) : Optional.empty(),
                "",
                "",
                Optional.empty(),
                postings);
    }

    static JournalEntry expecting(JournalEntry e, long net) {
        return new JournalEntry(
                e.key(),
                e.marketplaceId(),
                e.kind(),
                e.reference(),
                e.bankReference(),
                OptionalLong.of(net),
                e.reversesEntryId(),
                e.actor(),
                e.reason(),
                e.effectiveAt(),
                e.postings());
    }
}
