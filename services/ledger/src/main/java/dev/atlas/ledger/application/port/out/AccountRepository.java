package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.domain.Account;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.IdempotencyKey;
import java.util.Optional;

/** Outbound port: where accounts are kept. */
public interface AccountRepository {

    Optional<Account> findById(AccountId id);

    /** Holds the key until the transaction ends. Another call for the key waits here. */
    void lockOpeningKey(IdempotencyKey key);

    Optional<OpenedAccount> findByKey(IdempotencyKey key);

    void insert(AccountId id, IdempotencyKey key, AccountOpening opening);

    /** A write that changes nothing, so that the commit of a repeat waits like any other. */
    void confirm(AccountId id);
}
