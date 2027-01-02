package dev.atlas.ledger.application;

import dev.atlas.ledger.application.port.out.AccountRepository;
import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;

public final class GetBalanceService implements GetBalance {

    private final AccountRepository accounts;

    public GetBalanceService(AccountRepository accounts) {
        this.accounts = accounts;
    }

    @Override
    public Account getBalance(AccountId id) {
        return accounts.findById(id).orElseThrow(() -> new UnknownAccountException(id));
    }
}
