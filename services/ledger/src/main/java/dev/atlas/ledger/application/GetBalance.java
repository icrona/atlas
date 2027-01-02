package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;

/** Inbound port: the balance of one account. */
public interface GetBalance {

    /**
     * Returns the account with its balance.
     *
     * @throws UnknownAccountException when there is no such account
     * @throws LedgerStoreUnavailableException when the store cannot be reached
     */
    Account getBalance(AccountId id);
}
