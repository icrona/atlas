package dev.atlas.ledger.application;

import dev.atlas.ledger.application.RequestRefusedException.Reason;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.PlatformAccounts;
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
        // The allow-list gives recon one account, whatever it asks for (architecture, section 3.2).
        if (caller.service().equals(Caller.RECON) && !id.equals(PlatformAccounts.SUSPENSE)) {
            throw new RequestRefusedException(Reason.FORBIDDEN, "recon may read the balance of SUSPENSE only");
        }
        Function<LedgerSession, Optional<Account>> work =
                session -> session.accounts().findById(id);
        return ReadScope.read(caller, tenant, platform::execute, work)
                .orElseThrow(() -> new UnknownAccountException(id));
    }
}
