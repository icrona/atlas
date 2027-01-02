package dev.atlas.payments.application;

import dev.atlas.payments.domain.Caller;
import dev.atlas.payments.domain.SellerId;

/** Opens a seller's two accounts in the ledger and stores the wallet. Idempotent on the seller id. */
public interface RegisterSeller {

    /** The marketplace is the caller's: no request names it. */
    void register(Caller caller, SellerId sellerId);
}
