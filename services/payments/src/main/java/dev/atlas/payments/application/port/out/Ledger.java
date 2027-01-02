package dev.atlas.payments.application.port.out;

import dev.atlas.payments.domain.AccountId;
import dev.atlas.payments.domain.AccountOpening;
import dev.atlas.payments.domain.Caller;

/** Outbound port: the ledger, which is the only service that records money. */
public interface Ledger {

    /**
     * The account for this opening's key: opened now, or by an earlier call. The call acts for {@code actingFor}, whose
     * subject, role and scope the ledger is given. One attempt; throws {@code LedgerException} when it fails.
     */
    AccountId openAccount(Caller actingFor, AccountOpening opening);
}
