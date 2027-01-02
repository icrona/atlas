package dev.atlas.ledger.adapter.out.kafka;

import com.google.protobuf.InvalidProtocolBufferException;
import dev.atlas.contracts.ledger.events.v1.EntryPosted;
import dev.atlas.libs.outbox.EventEnvelope;
import dev.atlas.libs.outbox.OutboxRow;

/**
 * Where the ledger's events go, and what the outbox does not store about them: the topic's key is the entry id, and every
 * row is an {@code EntryPosted} (system design, "Event topology").
 */
public final class EntryPostedEvents {

    public static final String TOPIC = "ledger.entries.v1";

    private EntryPostedEvents() {}

    public static EventEnvelope envelope(OutboxRow row) {
        try {
            var entry = EntryPosted.parseFrom(row.payload()).getEntry().getId();
            if (entry.isEmpty()) {
                throw new IllegalStateException("The stored event names no entry");
            }
            return new EventEnvelope(entry, EntryPosted.getDescriptor().getName());
        } catch (InvalidProtocolBufferException e) {
            throw new IllegalStateException("The stored event cannot be read", e);
        }
    }
}
