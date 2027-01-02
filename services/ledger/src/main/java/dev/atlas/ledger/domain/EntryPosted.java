package dev.atlas.ledger.domain;

import java.time.Instant;
import java.util.UUID;

/** The domain event of a posting. */
public record EntryPosted(UUID eventId, PostedEntry entry, long aggregateVersion, Instant occurredAt) {}
