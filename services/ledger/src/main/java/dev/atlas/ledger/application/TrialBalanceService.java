package dev.atlas.ledger.application;

import dev.atlas.ledger.application.RequestRefusedException.Reason;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.TrialBalance;

public final class TrialBalanceService implements GetTrialBalance {

    private final PlatformUnitOfWork units;

    public TrialBalanceService(PlatformUnitOfWork units) {
        this.units = units;
    }

    @Override
    public TrialBalance trialBalance(Caller caller) {
        // It adds up every marketplace and the bank account, which no marketplace may see.
        if (caller.marketplaceId().isPresent()) {
            throw new RequestRefusedException(Reason.FORBIDDEN, "The trial balance needs platform scope");
        }
        return units.execute(session -> session.accounts().trialBalance(AccountOpening.LEDGER_CURRENCY));
    }
}
