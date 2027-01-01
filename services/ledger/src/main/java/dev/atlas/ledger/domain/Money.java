package dev.atlas.ledger.domain;

import java.util.Currency;
import java.util.Objects;

/** A whole number of minor units in one currency. Never floating point (ADR-0006). */
public record Money(long amountMinor, Currency currency) {

    public Money {
        Objects.requireNonNull(currency, "currency");
    }

    /** Fails for a code that is not in ISO 4217. */
    public static Money of(long amountMinor, String currencyCode) {
        return new Money(amountMinor, Currency.getInstance(currencyCode));
    }
}
