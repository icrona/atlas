package dev.atlas.ledger.application;

import dev.atlas.ledger.application.RequestRefusedException.Reason;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.Caller;
import java.util.Optional;
import java.util.function.Function;

public final class ListAccountsService implements ListAccounts {

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 200;

    private final PlatformUnitOfWork platform;
    private final TenantUnitOfWork tenant;

    public ListAccountsService(PlatformUnitOfWork platform, TenantUnitOfWork tenant) {
        this.platform = platform;
        this.tenant = tenant;
    }

    @Override
    public AccountPage list(
            Caller caller,
            Optional<String> ownerRef,
            Optional<AccountType> type,
            int limit,
            Optional<AccountId> cursor) {
        if (limit < 0) {
            throw new RequestRefusedException(Reason.VALIDATION_FAILED, "A limit is not below zero");
        }
        int size = limit == 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        Function<LedgerSession, AccountPage> work = session -> {
            // One statement, so one snapshot. One more than asked tells whether there is a further page.
            var accounts = session.accounts().findPage(ownerRef, type, cursor, size + 1);
            if (accounts.size() <= size) {
                return new AccountPage(accounts, Optional.empty());
            }
            var page = accounts.subList(0, size);
            return new AccountPage(page, Optional.of(page.getLast().account().id()));
        };
        return ReadScope.read(caller, tenant, platform::execute, work);
    }
}
