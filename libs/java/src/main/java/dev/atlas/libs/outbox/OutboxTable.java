package dev.atlas.libs.outbox;

import java.util.List;
import java.util.UUID;

/** A service's outbox table, as the relay uses it. The service owns the table and the SQL (ADR-0023). */
public interface OutboxTable {

    /**
     * The unpublished rows, at most {@code limit}, in {@code seq} order, each marked as taken. A row that was taken before
     * and never published is returned again. The mark is committed when this returns, so that no event leaves from a row
     * that only the primary holds (architecture, section 7.4).
     */
    List<OutboxRow> take(int limit);

    /** Marks these rows as published, and commits. */
    void markPublished(List<UUID> eventIds);
}
