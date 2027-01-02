package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.TrialBalance;

/** Inbound port: the trial balance. */
public interface GetTrialBalance {

    /** All balances added up by normal side. A caller of one marketplace may not ask. */
    TrialBalance trialBalance(Caller caller);
}
