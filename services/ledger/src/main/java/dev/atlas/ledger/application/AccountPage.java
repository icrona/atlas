package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.AccountId;
import java.util.List;
import java.util.Optional;

/** Accounts in id order, and where the next page starts. */
public record AccountPage(List<ListedAccount> accounts, Optional<AccountId> nextCursor) {

    public AccountPage {
        accounts = List.copyOf(accounts);
    }
}
