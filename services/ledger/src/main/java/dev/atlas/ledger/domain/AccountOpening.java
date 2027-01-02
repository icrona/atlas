package dev.atlas.ledger.domain;

import java.util.Currency;
import java.util.Objects;
import java.util.Optional;

/**
 * What an account is opened as. Two calls with one key ask for the same account only when all of this is equal. The
 * type decides the normal side and whether the balance may go below zero.
 */
public record AccountOpening(
        Optional<MarketplaceId> marketplaceId, AccountType type, String ownerRef, Currency currency) {

    /** Every account of version 1 is in Singapore dollars. The trial balance adds up one currency. */
    public static final Currency LEDGER_CURRENCY = Currency.getInstance("SGD");

    public AccountOpening {
        Objects.requireNonNull(marketplaceId, "marketplaceId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(ownerRef, "ownerRef");
        Objects.requireNonNull(currency, "currency");
        if (!Text.isStorable(ownerRef)) {
            throw new InvalidEntryException("Text has a character that cannot be stored");
        }
        if (!currency.equals(LEDGER_CURRENCY)) {
            throw new InvalidEntryException("An account is in " + LEDGER_CURRENCY);
        }
        // The platform's accounts are made by migrations, one of each. A second bank account would leave I4 open to
        // two readings.
        if (marketplaceId.isEmpty()) {
            throw new InvalidEntryException("A platform account cannot be opened, only an account of a marketplace");
        }
        if (!type.mayBeOwnedByAMarketplace()) {
            throw new InvalidEntryException("An account of type " + type + " cannot have this owner");
        }
    }
}
