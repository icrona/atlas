-- The id of the last entry of each account. A new entry's id is kept above it, so that a reader who pages by account
-- misses none, even when the database's clock steps back (system design, section 3).
--
-- Nullable and with no default, so the build before this one runs on the new schema. It does not write the column, so
-- the promise holds once every instance runs the new build.

ALTER TABLE ledger.accounts ADD COLUMN last_entry_id UUID;

/* [jooq ignore start] */
GRANT UPDATE (last_entry_id) ON ledger.accounts TO ledger_platform;

-- The migrator sees no row while row-level security is forced (V3). Both tables are forced again before the commit.
-- The column above already holds the lock on accounts, so no posting runs between the backfill and the commit.
ALTER TABLE ledger.accounts NO FORCE ROW LEVEL SECURITY;
ALTER TABLE ledger.postings NO FORCE ROW LEVEL SECURITY;

-- One step down the index on (account_id, entry_id) for each account.
UPDATE ledger.accounts a
SET last_entry_id = (SELECT p.entry_id FROM ledger.postings p WHERE p.account_id = a.id ORDER BY p.entry_id DESC LIMIT 1);

ALTER TABLE ledger.accounts FORCE ROW LEVEL SECURITY;
ALTER TABLE ledger.postings FORCE ROW LEVEL SECURITY;
/* [jooq ignore stop] */
