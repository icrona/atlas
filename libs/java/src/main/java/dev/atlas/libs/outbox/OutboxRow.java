package dev.atlas.libs.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * One unpublished row. {@code payload} is sent as it is stored. {@code traceparent} is the trace that wrote the row,
 * or null. {@code writtenAt} is when, for the age of the oldest unpublished row.
 */
public record OutboxRow(UUID eventId, long seq, byte[] payload, String traceparent, Instant writtenAt) {}
