package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountType;
import dev.atlas.ledger.domain.Caller;
import java.util.Optional;

/** Inbound port: accounts with their balances, a page at a time. */
public interface ListAccounts {

    /**
     * Accounts after the cursor, in id order, all read from one snapshot. A caller of one marketplace sees that
     * marketplace's accounts only. A limit of zero means the default, and the page may be smaller than asked.
     */
    AccountPage list(
            Caller caller,
            Optional<String> ownerRef,
            Optional<AccountType> type,
            int limit,
            Optional<AccountId> cursor);
}
