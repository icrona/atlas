package dev.atlas.ledger.application;

import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.Caller;
import java.util.Optional;
import java.util.function.Function;

public final class GetBalanceService implements GetBalance {

    private final PlatformUnitOfWork platform;
    private final TenantUnitOfWork tenant;

    public GetBalanceService(PlatformUnitOfWork platform, TenantUnitOfWork tenant) {
        this.platform = platform;
        this.tenant = tenant;
    }

    @Override
    public Account getBalance(Caller caller, AccountId id) {
        Function<LedgerSession, Optional<Account>> work =
                session -> session.accounts().findById(id);
        return ReadScope.read(caller, tenant, platform::execute, work)
                .orElseThrow(() -> new UnknownAccountException(id));
    }
}
