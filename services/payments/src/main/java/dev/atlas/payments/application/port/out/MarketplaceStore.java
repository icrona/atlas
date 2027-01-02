package dev.atlas.payments.application.port.out;

import dev.atlas.payments.domain.FeeRule;
import dev.atlas.payments.domain.MarketplaceAccounts;
import dev.atlas.payments.domain.MarketplaceId;

/** Outbound port: what registration stores of a marketplace, its accounts and its fee rule. */
public interface MarketplaceStore {

    /** Whether the marketplace is registered. When it is, writes so, so that the commit waits for a standby. */
    boolean confirm(MarketplaceId marketplaceId);

    /** Whether the marketplace is registered. Reads only, so the tenant may ask about its own. */
    boolean registered(MarketplaceId marketplaceId);

    /** Stores the accounts and the fee rule. What is stored already stays as it is. */
    void save(MarketplaceAccounts accounts, FeeRule feeRule);
}
