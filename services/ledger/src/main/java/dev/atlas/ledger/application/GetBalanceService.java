package dev.atlas.ledger.application;

import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;

public final class GetBalanceService implements GetBalance {

    private final PlatformUnitOfWork units;

    public GetBalanceService(PlatformUnitOfWork units) {
        this.units = units;
    }

    @Override
    public Account getBalance(AccountId id) {
        return units.execute(session -> session.accounts().findById(id))
                .orElseThrow(() -> new UnknownAccountException(id));
    }
}
