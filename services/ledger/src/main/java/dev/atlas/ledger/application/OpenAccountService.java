package dev.atlas.ledger.application;

import dev.atlas.ledger.application.RequestRefusedException.Reason;
import dev.atlas.ledger.application.port.out.LedgerSession;
import dev.atlas.ledger.application.port.out.PlatformUnitOfWork;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.IdempotencyKey;
import java.time.Clock;

public final class OpenAccountService implements OpenAccount {

    private final PlatformUnitOfWork units;
    private final Clock clock;
    private final UuidV7 ids;

    public OpenAccountService(PlatformUnitOfWork units, Clock clock, UuidV7 ids) {
        this.units = units;
        this.clock = clock;
        this.ids = ids;
    }

    @Override
    public AccountId open(Caller caller, IdempotencyKey key, AccountOpening opening) {
        if (!caller.service().equals(Caller.PAYMENTS)
                || caller.marketplaceId().isPresent() && !caller.marketplaceId().equals(opening.marketplaceId())) {
            throw new RequestRefusedException(Reason.FORBIDDEN, "The caller may not open this account");
        }
        try {
            return units.execute(session -> open(session, key, opening));
        } catch (KeyTakenException e) {
            // The lock makes this unlikely. The unique key is what guarantees one account.
            return units.execute(session -> open(session, key, opening));
        }
    }

    private AccountId open(LedgerSession session, IdempotencyKey key, AccountOpening opening) {
        var accounts = session.accounts();
        // Calls with one key run one after the other, so the second finds the account of the first.
        accounts.lockOpeningKey(key);
        var existing = accounts.findByKey(key);
        if (existing.isPresent()) {
            if (!existing.get().opening().equals(opening)) {
                throw new RequestRefusedException(
                        Reason.IDEMPOTENCY_CONFLICT, "The key has an account that was opened differently");
            }
            // "Already done" is said only after a standby has it (system design, section 3).
            accounts.confirm(existing.get().id());
            return existing.get().id();
        }
        var id = new AccountId(ids.at(clock.instant()));
        accounts.insert(id, key, opening);
        return id;
    }
}
