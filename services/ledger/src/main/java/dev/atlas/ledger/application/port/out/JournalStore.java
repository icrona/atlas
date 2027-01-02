package dev.atlas.ledger.application.port.out;

import dev.atlas.ledger.application.RecordedEntry;
import dev.atlas.ledger.domain.AccountId;
import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.RequestHash;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Outbound port: the journal. Entries are added and read, never changed. */
public interface JournalStore {

    /** {@code postingIds} has one id for each posting of the entry, in the same order. */
    void insert(RecordedEntry entry, List<UUID> postingIds, RequestHash hash, Optional<String> traceparent);

    boolean exists(EntryId id);

    Optional<RecordedEntry> findById(EntryId id);

    /** At most {@code limit} entries with an id above {@code after}, in id order. */
    List<RecordedEntry> findPage(Optional<AccountId> accountId, Optional<EntryId> after, int limit);
}
