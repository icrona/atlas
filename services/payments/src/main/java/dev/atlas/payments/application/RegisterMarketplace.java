package dev.atlas.payments.application;

import dev.atlas.payments.domain.Caller;
import dev.atlas.payments.domain.FeeRule;
import dev.atlas.payments.domain.MarketplaceId;

/** Opens a marketplace's accounts in the ledger and stores its fee rule. Idempotent on the marketplace id. */
public interface RegisterMarketplace {

    /** A stored fee rule is never overwritten. */
    void register(Caller caller, MarketplaceId marketplaceId, FeeRule feeRule);
}
