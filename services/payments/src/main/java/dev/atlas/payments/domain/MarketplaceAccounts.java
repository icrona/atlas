package dev.atlas.payments.domain;

import java.util.Objects;

/** The three accounts of a marketplace in the ledger. */
public record MarketplaceAccounts(
        MarketplaceId marketplaceId, AccountId fees, AccountId payoutsInTransit, AccountId refundsInTransit) {

    public MarketplaceAccounts {
        Objects.requireNonNull(marketplaceId, "marketplaceId");
        Objects.requireNonNull(fees, "fees");
        Objects.requireNonNull(payoutsInTransit, "payoutsInTransit");
        Objects.requireNonNull(refundsInTransit, "refundsInTransit");
    }
}
