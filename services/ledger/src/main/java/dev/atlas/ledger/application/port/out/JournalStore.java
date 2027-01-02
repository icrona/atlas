package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.application.RecordedEntry;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.EntryId;
import java.util.List;
import java.util.Optional;

/** Outbound port: the journal. Entries are added (by {@link EntryWriter}) and read, never changed. */
public interface JournalStore {

    Optional<RecordedEntry> findById(EntryId id);

    /** Whether a reversal of this entry has been posted. */
    boolean isReversed(EntryId id);

    /** At most {@code limit} entries with an id above {@code after}, in id order. */
    List<RecordedEntry> findPage(Optional<AccountId> accountId, Optional<EntryId> after, int limit);
}
