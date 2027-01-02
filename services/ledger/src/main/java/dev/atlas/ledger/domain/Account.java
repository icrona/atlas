package dev.atlas.ledger.domain;

import java.util.Objects;

/** A named place in the ledger where value sits. Not a bank account. The balance is on the type's normal side. */
public record Account(AccountId id, AccountType type, Money balance, Owner owner) {

    public Account {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(balance, "balance");
        Objects.requireNonNull(owner, "owner");
        if (owner instanceof Owner.Platform && !type.mayBeOwnedByThePlatform()
                || owner instanceof Owner.Marketplace && !type.mayBeOwnedByAMarketplace()) {
            throw new IllegalArgumentException("An account of type " + type + " cannot have this owner");
        }
    }

    /** For reads that do not need the owner. Such an account cannot be posted to. */
    public Account(AccountId id, AccountType type, Money balance) {
        this(id, type, balance, Owner.UNKNOWN);
    }

    /**
     * The account after one posting. The limit is not checked here: it applies to the balance after the whole entry
     * ({@link #breaksLimit()}). Fails for a posting on another account, in another currency, or on overflow.
     */
    public Account apply(Posting posting) {
        if (!posting.accountId().equals(id)) {
            throw new IllegalArgumentException("The posting is on another account");
        }
        var after =
                posting.side() == type.normalSide() ? balance.plus(posting.amount()) : balance.minus(posting.amount());
        return withBalance(after);
    }

    public Account withBalance(Money newBalance) {
        if (!newBalance.currency().equals(balance.currency())) {
            throw new IllegalArgumentException("The currency of an account never changes");
        }
        return new Account(id, type, newBalance, owner);
    }

    /** I3: an account that may not go below zero is below zero. */
    public boolean breaksLimit() {
        return !type.mayGoNegative() && balance.isNegative();
    }
}
