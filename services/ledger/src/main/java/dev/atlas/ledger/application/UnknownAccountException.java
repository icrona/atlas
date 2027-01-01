package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.AccountId;

public final class UnknownAccountException extends RuntimeException {

    public UnknownAccountException(AccountId id) {
        super("No account " + id);
    }
}
