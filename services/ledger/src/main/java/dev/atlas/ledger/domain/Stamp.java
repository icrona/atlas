package dev.atlas.ledger.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** What the caller of the decision supplies, so that the decision has no clock and no randomness. */
public record Stamp(EntryId entryId, UUID eventId, Instant now) {

    public Stamp {
        Objects.requireNonNull(entryId, "entryId");
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(now, "now");
    }
}
