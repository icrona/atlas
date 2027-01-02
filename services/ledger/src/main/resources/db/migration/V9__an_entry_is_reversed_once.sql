-- The entries that a reversal has undone. A unique index on journal_entries.reverses_entry_id is not possible: a
-- partitioned table needs the partition key in it. So this table is not partitioned, like entry_answers, and its
-- primary key refuses a second reversal of one entry.
--
-- The build before this one runs on the new schema. It does not write this table, so a reversal it posts after this
-- migration (during a rolling update, or after an image rollback) is not listed, and the new build would accept a second
-- one. The promise holds once every instance runs the new build and the backfill below has run again, in a later
-- migration. The checker's reversed-entry check shows the gap until then.
--
-- The backfill locks journal_entries against reads and writes until the commit, which is the time of one scan of every
-- partition: the pointer has no index. That is acceptable only while the journal is small. No weaker lock does the job:
-- the migrator sees no row while row-level security is forced (V3), and lifting that takes this lock.
CREATE TABLE ledger.reversed_entries (
    entry_id UUID NOT NULL PRIMARY KEY
);

/* [jooq ignore start] */
GRANT SELECT, INSERT ON ledger.reversed_entries TO ledger_platform;
GRANT SELECT ON ledger.reversed_entries TO ledger_checker;

ALTER TABLE ledger.journal_entries NO FORCE ROW LEVEL SECURITY;
-- An earlier build could reverse one entry twice, and a later run of this finds rows that are there already.
INSERT INTO ledger.reversed_entries (entry_id)
SELECT reverses_entry_id
FROM ledger.journal_entries
WHERE kind IN ('payin-reverse', 'settle-reverse') AND reverses_entry_id IS NOT NULL
ON CONFLICT DO NOTHING;
ALTER TABLE ledger.journal_entries FORCE ROW LEVEL SECURITY;
/* [jooq ignore stop] */
