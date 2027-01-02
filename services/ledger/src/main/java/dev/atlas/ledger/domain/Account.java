package dev.atlas.ledger.domain;

import java.math.BigInteger;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A named place in the ledger where value sits. Not a bank account. The balance is on the type's normal side. The last
 * entry is the one with the greatest id that has a posting on the account.
 */
public record Account(AccountId id, AccountType type, Money balance, Owner owner, Optional<EntryId> lastEntryId) {

    public Account {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(balance, "balance");
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(lastEntryId, "lastEntryId");
        if (owner instanceof Owner.Platform && !type.mayBeOwnedByThePlatform()
                || owner instanceof Owner.Marketplace && !type.mayBeOwnedByAMarketplace()) {
            throw new IllegalArgumentException("An account of type " + type + " cannot have this owner");
        }
    }

    /** An account with no entry yet. */
    public Account(AccountId id, AccountType type, Money balance, Owner owner) {
        this(id, type, balance, owner, Optional.empty());
    }

    /** For reads that do not need the owner. Such an account cannot be posted to. */
    public Account(AccountId id, AccountType type, Money balance) {
        this(id, type, balance, Owner.UNKNOWN);
    }

    /**
     * The account after all the postings of one entry on it; empty when the balance does not fit. The postings are added
     * up first, so their order does not matter. The limit is not checked here ({@link #breaksLimit()}). Fails for a
     * posting on another account or in another currency.
     */
    public Optional<Account> apply(List<Posting> postings) {
        var after = BigInteger.valueOf(balance.amountMinor());
        for (var posting : postings) {
            if (!posting.accountId().equals(id) || !posting.amount().currency().equals(balance.currency())) {
                throw new IllegalArgumentException("The posting is not for this account and its currency");
            }
            var amount = BigInteger.valueOf(posting.amount().amountMinor());
            after = posting.side() == type.normalSide() ? after.add(amount) : after.subtract(amount);
        }
        return after.bitLength() < Long.SIZE
                ? Optional.of(withBalance(new Money(after.longValue(), balance.currency())))
                : Optional.empty();
    }

    public Account withBalance(Money newBalance) {
        if (!newBalance.currency().equals(balance.currency())) {
            throw new IllegalArgumentException("The currency of an account never changes");
        }
        return new Account(id, type, newBalance, owner, lastEntryId);
    }

    /** I3: an account that may not go below zero is below zero. */
    public boolean breaksLimit() {
        return !type.mayGoNegative() && balance.isNegative();
    }
}
