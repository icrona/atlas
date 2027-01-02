package dev.atlas.ledger.domain;

import java.util.Objects;

/** One line of a journal entry. The entry checks that the amount is above zero. */
public record Posting(AccountId accountId, Side side, Money amount) {

    public Posting {
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(amount, "amount");
    }
}
