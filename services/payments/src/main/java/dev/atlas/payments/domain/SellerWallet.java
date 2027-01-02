package dev.atlas.payments.domain;

import java.util.Objects;

/** A seller's two balances, by the ids of their accounts in the ledger. */
public record SellerWallet(SellerId sellerId, MarketplaceId marketplaceId, AccountId pending, AccountId available) {

    public SellerWallet {
        Objects.requireNonNull(sellerId, "sellerId");
        Objects.requireNonNull(marketplaceId, "marketplaceId");
        Objects.requireNonNull(pending, "pending");
        Objects.requireNonNull(available, "available");
    }
}
