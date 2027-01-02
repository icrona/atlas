package dev.atlas.payments.application;

import dev.atlas.payments.application.RequestRefusedException.Reason;
import dev.atlas.payments.application.port.out.Ledger;
import dev.atlas.payments.application.port.out.TenantUnitOfWork;
import dev.atlas.payments.domain.AccountId;
import dev.atlas.payments.domain.AccountOpening;
import dev.atlas.payments.domain.AccountType;
import dev.atlas.payments.domain.Caller;
import dev.atlas.payments.domain.MarketplaceId;
import dev.atlas.payments.domain.SellerId;
import dev.atlas.payments.domain.SellerWallet;

public final class RegisterSellerService implements RegisterSeller {

    private final TenantUnitOfWork units;
    private final Ledger ledger;

    public RegisterSellerService(TenantUnitOfWork units, Ledger ledger) {
        this.units = units;
        this.ledger = ledger;
    }

    @Override
    public void register(Caller caller, SellerId sellerId) {
        var marketplaceId = caller.marketplaceId()
                .orElseThrow(() -> new RequestRefusedException(Reason.FORBIDDEN, "A seller belongs to a marketplace"));
        if (units.execute(marketplaceId, session -> session.sellerWallets().confirm(sellerId))) {
            return;
        }
        // The marketplace is ACTIVE once its accounts are stored (system design, S0). Sellers are refused until then.
        if (!units.execute(marketplaceId, session -> session.marketplaces().registered(marketplaceId))) {
            throw new RequestRefusedException(Reason.INVALID_STATE, "The marketplace is not registered");
        }
        var wallet = new SellerWallet(
                sellerId,
                marketplaceId,
                open(caller, marketplaceId, sellerId, AccountType.SELLER_PENDING),
                open(caller, marketplaceId, sellerId, AccountType.SELLER_AVAILABLE));
        // Another marketplace's wallet under this id is invisible here, so the save stores nothing and says so.
        if (!units.execute(marketplaceId, session -> session.sellerWallets().save(wallet))) {
            throw unknown();
        }
    }

    private AccountId open(Caller caller, MarketplaceId marketplaceId, SellerId sellerId, AccountType type) {
        try {
            return ledger.openAccount(caller, AccountOpening.ofSeller(marketplaceId, sellerId, type));
        } catch (LedgerException e) {
            // The key names the seller alone, so the ledger has it for another marketplace.
            if (e.outcome() == LedgerException.Outcome.KEY_USED_DIFFERENTLY) {
                throw unknown();
            }
            throw e;
        }
    }

    // The same answer as for a seller that does not exist: a marketplace learns nothing of another's.
    private static RequestRefusedException unknown() {
        return new RequestRefusedException(Reason.NOT_FOUND, "There is no such seller");
    }
}
