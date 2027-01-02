-- The entries that a reversal has undone. A unique index on journal_entries.reverses_entry_id is not possible: a
-- partitioned table needs the partition key in it. So this table is not partitioned, like entry_answers, and its
-- primary key refuses a second reversal of one entry.
CREATE TABLE ledger.reversed_entries (
    entry_id UUID NOT NULL PRIMARY KEY
);

/* [jooq ignore start] */
GRANT SELECT, INSERT ON ledger.reversed_entries TO ledger_platform;

-- The entries reversed before this table existed. An earlier build could reverse one twice, hence DISTINCT. The
-- migrator sees no row of the journal while row-level security is forced (V3).
ALTER TABLE ledger.journal_entries NO FORCE ROW LEVEL SECURITY;
INSERT INTO ledger.reversed_entries (entry_id)
SELECT DISTINCT reverses_entry_id
FROM ledger.journal_entries
WHERE kind IN ('payin-reverse', 'settle-reverse') AND reverses_entry_id IS NOT NULL;
ALTER TABLE ledger.journal_entries FORCE ROW LEVEL SECURITY;
/* [jooq ignore stop] */
