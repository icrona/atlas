package dev.atlas.payments.application;

import dev.atlas.payments.application.port.out.Ledger;
import dev.atlas.payments.application.port.out.PlatformUnitOfWork;
import dev.atlas.payments.domain.AccountId;
import dev.atlas.payments.domain.AccountOpening;
import dev.atlas.payments.domain.AccountType;
import dev.atlas.payments.domain.Caller;
import dev.atlas.payments.domain.FeeRule;
import dev.atlas.payments.domain.MarketplaceAccounts;
import dev.atlas.payments.domain.MarketplaceId;

public final class RegisterMarketplaceService implements RegisterMarketplace {

    private final PlatformUnitOfWork units;
    private final Ledger ledger;

    public RegisterMarketplaceService(PlatformUnitOfWork units, Ledger ledger) {
        this.units = units;
        this.ledger = ledger;
    }

    @Override
    public void register(Caller caller, MarketplaceId marketplaceId, FeeRule feeRule) {
        if (caller.marketplaceId().isPresent()) {
            throw new RequestRefusedException(
                    RequestRefusedException.Reason.FORBIDDEN, "A marketplace cannot register itself");
        }
        // "Already done" is said only after a standby has it (system design, section 3), so a repeat writes first.
        if (units.execute(session -> session.marketplaces().confirm(marketplaceId))) {
            return;
        }
        // No database connection is held while the ledger is called. Each opening is idempotent.
        var accounts = new MarketplaceAccounts(
                marketplaceId,
                open(caller, marketplaceId, AccountType.MARKETPLACE_FEES),
                open(caller, marketplaceId, AccountType.PAYOUTS_IN_TRANSIT),
                open(caller, marketplaceId, AccountType.REFUNDS_IN_TRANSIT));
        units.execute(session -> {
            session.marketplaces().save(accounts, feeRule);
            return null;
        });
    }

    private AccountId open(Caller caller, MarketplaceId marketplaceId, AccountType type) {
        return ledger.openAccount(caller, AccountOpening.ofMarketplace(marketplaceId, type));
    }
}
