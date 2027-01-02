package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import java.util.Optional;

/** Outbound port: where accounts are kept. */
public interface AccountRepository {

    Optional<Account> findById(AccountId id);
}
