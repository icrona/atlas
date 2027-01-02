package dev.atlas.payments.domain;

import java.util.Currency;
import java.util.Objects;
import java.util.UUID;

/**
 * One account to open in the ledger. The ledger opens it once for its key, so a registration that stopped half way
 * can be run again.
 */
public record AccountOpening(String idempotencyKey, MarketplaceId marketplaceId, AccountType type, String ownerRef) {

    /** Every account of version 1 is in Singapore dollars. */
    public static final Currency CURRENCY = Currency.getInstance("SGD");

    public AccountOpening {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey");
        Objects.requireNonNull(marketplaceId, "marketplaceId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(ownerRef, "ownerRef");
    }

    /** One of the marketplace's own accounts, with the key {@code marketplace:{marketplace id}:{type}}. */
    public static AccountOpening ofMarketplace(MarketplaceId marketplaceId, AccountType type) {
        return new AccountOpening(
                key("marketplace", marketplaceId.value(), type), marketplaceId, type, marketplaceId.toString());
    }

    /** One of a seller's two balances, with the key {@code seller:{seller id}:{type}} and the seller as the owner. */
    public static AccountOpening ofSeller(MarketplaceId marketplaceId, SellerId sellerId, AccountType type) {
        return new AccountOpening(key("seller", sellerId.value(), type), marketplaceId, type, sellerId.toString());
    }

    private static String key(String owner, UUID id, AccountType type) {
        return owner + ":" + id + ":" + type.name();
    }
}
