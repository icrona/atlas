package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.Caller;
import dev.atlas.ledger.domain.JournalEntry;

/** Inbound port: posts one journal entry, the only way a balance changes. */
public interface PostEntry {

    /**
     * The first answer for the entry's key is its answer for ever.
     *
     * @throws RequestRefusedException when nothing is written and the key stays as it was
     * @throws LedgerBusyException when a lock or a statement timed out
     * @throws LedgerStoreUnavailableException when the outcome is unknown or the store cannot be reached
     * @throws MissingPartitionException when the journal has no partition for this month
     */
    PostResult post(Caller caller, JournalEntry entry);
}
