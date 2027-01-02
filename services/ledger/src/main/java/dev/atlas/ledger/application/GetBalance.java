package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.Caller;

/** Inbound port: the balance of one account. */
public interface GetBalance {

    /**
     * Returns the account with its balance. A caller of one marketplace sees that marketplace's accounts only.
     *
     * @throws UnknownAccountException when there is no such account that the caller may see
     * @throws LedgerStoreUnavailableException when the store cannot be reached
     */
    Account getBalance(Caller caller, AccountId id);
}
