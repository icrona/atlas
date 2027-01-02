package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.EntryId;
import java.util.List;
import java.util.Optional;

/** Entries in id order, and where the next page starts. */
public record EntryPage(List<RecordedEntry> entries, Optional<EntryId> nextCursor) {

    public EntryPage {
        entries = List.copyOf(entries);
    }
}
