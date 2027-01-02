package dev.atlas.ledger.application;

import dev.atlas.ledger.domain.EntryId;
import dev.atlas.ledger.domain.EntryKind;
import dev.atlas.ledger.domain.IdempotencyKey;
import dev.atlas.ledger.domain.JournalEntry;
import dev.atlas.ledger.domain.MarketplaceId;
import dev.atlas.ledger.domain.PostedEntry;
import dev.atlas.ledger.domain.Posting;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * An entry as the journal holds it. It has no expected net: that belongs to the request, and is not stored. Times are
 * cut to microseconds, which is what the database keeps, so the first answer and a repeat are the same.
 */
public record RecordedEntry(
        EntryId id,
        IdempotencyKey key,
        Optional<MarketplaceId> marketplaceId,
        EntryKind kind,
        String reference,
        String bankReference,
        Optional<EntryId> reversesEntryId,
        String actor,
        String reason,
        Instant effectiveAt,
        Instant createdAt,
        List<Posting> postings) {

    public RecordedEntry {
        postings = List.copyOf(postings);
    }

    /** An entry with no effective time of its own took effect when the ledger wrote it. */
    static RecordedEntry of(PostedEntry posted) {
        JournalEntry entry = posted.entry();
        return new RecordedEntry(
                posted.id(),
                entry.key(),
                entry.marketplaceId(),
                entry.kind(),
                entry.reference(),
                entry.bankReference(),
                entry.reversesEntryId(),
                entry.actor(),
                entry.reason(),
                entry.effectiveAt().orElse(posted.postedAt()).truncatedTo(ChronoUnit.MICROS),
                posted.postedAt(),
                entry.postings());
    }
}
