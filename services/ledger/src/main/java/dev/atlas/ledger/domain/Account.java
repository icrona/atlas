package dev.atlas.ledger.domain;

import java.util.Objects;

/** A named place in the ledger where value sits. Not a bank account. */
public record Account(AccountId id, AccountType type, Money balance) {

    public Account {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(balance, "balance");
    }
}
