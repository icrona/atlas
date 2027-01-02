package dev.atlas.ledger.application;

import dev.atlas.ledger.application.RequestRefusedException.Reason;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.application.port.out.TenantUnitOfWork;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.PlatformAccounts;
import java.util.Optional;
import java.util.function.Function;

public final class ListEntriesService implements ListEntries {

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 200;

    private final PlatformUnitOfWork platform;
    private final TenantUnitOfWork tenant;

    public ListEntriesService(PlatformUnitOfWork platform, TenantUnitOfWork tenant) {
        this.platform = platform;
        this.tenant = tenant;
    }

    @Override
    public EntryPage list(Caller caller, Optional<AccountId> accountId, int limit, Optional<EntryId> cursor) {
        // The allow-list gives recon one account's entries, so a listing with no account is refused too.
        if (caller.service().equals(Caller.RECON)
                && !accountId.equals(Optional.of(PlatformAccounts.BANK_SAFEGUARDING))) {
            throw new RequestRefusedException(Reason.FORBIDDEN, "recon may list the entries of BANK_SAFEGUARDING only");
        }
        if (limit < 0) {
            throw new RequestRefusedException(Reason.VALIDATION_FAILED, "A limit is not below zero");
        }
        int size = limit == 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        Function<LedgerSession, EntryPage> work = session -> {
            // One more than asked tells whether there is a further page.
            var entries = session.journal().findPage(accountId, cursor, size + 1);
            if (entries.size() <= size) {
                return new EntryPage(entries, Optional.empty());
            }
            var page = entries.subList(0, size);
            return new EntryPage(page, Optional.of(page.getLast().id()));
        };
        return ReadScope.read(caller, tenant, platform::execute, work);
    }
}
