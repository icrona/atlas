package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.EntryId;
import java.util.Optional;

/** Inbound port: the journal, a page at a time. */
public interface ListEntries {

    /**
     * Entries after the cursor, in id order. A limit of zero means the default, and the page may be smaller than asked.
     * With an account, only the entries with a posting on it.
     */
    EntryPage list(Caller caller, Optional<AccountId> accountId, int limit, Optional<EntryId> cursor);
}
