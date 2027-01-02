package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.IdempotencyKey;

/** Inbound port: opens an account, once for each key. */
public interface OpenAccount {

    /**
     * The account of the key. A repeat with the same body gets the same id.
     *
     * @throws RequestRefusedException for another body under the key, or a caller that may not open it
     */
    AccountId open(Caller caller, IdempotencyKey key, AccountOpening opening);
}
