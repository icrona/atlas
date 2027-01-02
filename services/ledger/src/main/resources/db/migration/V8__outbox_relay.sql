-- The outbox relay (brief M3a-1, "The relay"): it takes rows and marks them, and finds them by what is unpublished.

/* [jooq ignore start] */
GRANT UPDATE (taken_at, published_at) ON ledger.outbox TO ledger_platform;

-- Partial, so that it holds only the rows that still wait, however long the table grows.
CREATE INDEX outbox_unpublished_idx ON ledger.outbox (seq) WHERE published_at IS NULL;
/* [jooq ignore stop] */
