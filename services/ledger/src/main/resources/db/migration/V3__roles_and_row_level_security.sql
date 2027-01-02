-- What each runtime role may do (architecture, section 4.6). The roles are made by db/init-roles.sh.
-- No runtime role may update or delete a journal row (I2), and none has a right on a partition itself: rows are
-- reached through the parent table only, where the policies apply.

/* [jooq ignore start] */
GRANT USAGE ON SCHEMA ledger TO ledger_tenant, ledger_checker;

-- Tenant: work for one marketplace. It has no right on entry_answers, bank_movements or outbox: they have no
-- marketplace column to filter on, and posting is platform work.
GRANT SELECT ON ledger.accounts TO ledger_tenant;
GRANT SELECT, INSERT ON ledger.journal_entries, ledger.postings TO ledger_tenant;

-- Platform: posting, opening accounts, the trial balance, the schedulers. It can already read accounts (V1).
GRANT INSERT ON ledger.accounts TO ledger_platform;
-- SELECT ... FOR UPDATE needs the right to update at least one column.
GRANT UPDATE (balance_minor, version) ON ledger.accounts TO ledger_platform;
GRANT SELECT, INSERT ON ledger.journal_entries, ledger.postings TO ledger_platform;
GRANT SELECT, INSERT ON ledger.entry_answers TO ledger_platform;
GRANT UPDATE (confirmed_at) ON ledger.entry_answers TO ledger_platform;
GRANT SELECT, INSERT ON ledger.bank_movements TO ledger_platform;
GRANT UPDATE (net_minor) ON ledger.bank_movements TO ledger_platform;
-- The relay, and its right to mark rows, arrive in milestone 3.
GRANT SELECT, INSERT ON ledger.outbox TO ledger_platform;
GRANT USAGE ON SEQUENCE ledger.outbox_seq TO ledger_platform;
GRANT EXECUTE ON FUNCTION ledger.create_month_partitions(DATE) TO ledger_platform;

-- Checker: reads everything, writes nothing.
GRANT SELECT ON ledger.accounts, ledger.journal_entries, ledger.postings, ledger.entry_answers,
    ledger.bank_movements, ledger.outbox TO ledger_checker;

-- Row-level security. FORCE applies the policies to the owner too. There is deliberately no policy for the migrator,
-- so it sees no row of these tables: a later migration that must change rows says so, with
-- ALTER TABLE ... NO FORCE ROW LEVEL SECURITY before and FORCE after, in its own transaction.
ALTER TABLE ledger.accounts ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger.accounts FORCE ROW LEVEL SECURITY;
ALTER TABLE ledger.journal_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger.journal_entries FORCE ROW LEVEL SECURITY;
ALTER TABLE ledger.postings ENABLE ROW LEVEL SECURITY;
ALTER TABLE ledger.postings FORCE ROW LEVEL SECURITY;

CREATE POLICY platform_all ON ledger.accounts TO ledger_platform USING (true) WITH CHECK (true);
CREATE POLICY platform_all ON ledger.journal_entries TO ledger_platform USING (true) WITH CHECK (true);
CREATE POLICY platform_all ON ledger.postings TO ledger_platform USING (true) WITH CHECK (true);
CREATE POLICY checker_reads ON ledger.accounts FOR SELECT TO ledger_checker USING (true);
CREATE POLICY checker_reads ON ledger.journal_entries FOR SELECT TO ledger_checker USING (true);
CREATE POLICY checker_reads ON ledger.postings FOR SELECT TO ledger_checker USING (true);

-- The tenant's marketplace is the setting atlas.marketplace_id, set for one transaction. A session that has used it
-- once reads '' afterwards, not null, hence nullif. With no marketplace the comparison is null, and no row passes.
-- A tenant also sees the platform's accounts, because its entries touch them (BANK_SAFEGUARDING), but only once it
-- has named a marketplace. It does not see entries or postings that have no marketplace.
CREATE POLICY tenant_reads ON ledger.accounts FOR SELECT TO ledger_tenant
    USING (marketplace_id = nullif(current_setting('atlas.marketplace_id', true), '')::uuid
        OR (marketplace_id IS NULL AND nullif(current_setting('atlas.marketplace_id', true), '') IS NOT NULL));
CREATE POLICY tenant_rows ON ledger.journal_entries TO ledger_tenant
    USING (marketplace_id = nullif(current_setting('atlas.marketplace_id', true), '')::uuid)
    WITH CHECK (marketplace_id = nullif(current_setting('atlas.marketplace_id', true), '')::uuid);
CREATE POLICY tenant_rows ON ledger.postings TO ledger_tenant
    USING (marketplace_id = nullif(current_setting('atlas.marketplace_id', true), '')::uuid)
    WITH CHECK (marketplace_id = nullif(current_setting('atlas.marketplace_id', true), '')::uuid);
/* [jooq ignore stop] */
