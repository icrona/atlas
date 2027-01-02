package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.AccountOpening;

/** An account that was opened by a call, with what that call asked for. */
public record OpenedAccount(AccountId id, AccountOpening opening) {}
