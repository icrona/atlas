package dev.atlas.ledger.domain;

import java.time.Instant;

/** A journal entry as written. It is never changed (I2). */
public record PostedEntry(EntryId id, JournalEntry entry, Instant postedAt) {}
